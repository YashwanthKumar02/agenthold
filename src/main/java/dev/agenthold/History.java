package dev.agenthold;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/**
 * Every decision and change, in the order it happened. The codes are made with a key that is not in the database, so
 * someone who can only change the database cannot make an edit look right.
 */
@Service
class History {

	private static final String DEVELOPMENT_KEY = "dev-only-history-key";

	private static final int PAGE = 1_000;

	/** The actor is null when AgentHold did it itself, for example when a hold expired. */
	record Entry(long id, String tenantId, UUID budgetId, long seq, OffsetDateTime createdAt, String actor,
			String event, UUID holdId, String agentId, String action, String target, Long amount, String detail,
			String code) {
	}

	record Problem(UUID budgetId, String budget, String detail) {
	}

	record Check(long entries, List<Problem> problems) {
	}

	private record Head(UUID id, String name, String tenantId, long historySeq, String historyCode) {
	}

	private final JdbcClient jdbc;

	private final SecretKeySpec key;

	History(JdbcClient jdbc, @Value("${agenthold.history-key}") String key, @Value("${agenthold.issuer}") String issuer) {
		if (key.length() < 16) {
			throw new IllegalArgumentException("agenthold.history-key must have at least 16 characters");
		}
		String host = URI.create(issuer).getHost();
		if (key.equals(DEVELOPMENT_KEY) && !"localhost".equals(host) && !"127.0.0.1".equals(host)) {
			throw new IllegalArgumentException(
					"Set agenthold.history-key to your own secret. The development key is public.");
		}
		this.jdbc = jdbc;
		this.key = new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), "HmacSHA256");
	}

	/** Call inside the transaction that makes the change, after locking the hold. */
	void add(UUID budgetId, String actor, String event, Hold hold, Long amount, String detail) {
		// Not "for update": that would wait for requests whose new hold points at this budget, while they wait for us.
		Head head = jdbc.sql("""
				select id, name, tenant_id, history_seq, history_code from budget where id = ? for no key update""")
			.param(budgetId)
			.query(Head.class)
			.single();
		// Postgres keeps microseconds, and the code must be the same when read back.
		var now = OffsetDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.MICROS);
		var entry = new Entry(0, head.tenantId(), budgetId, head.historySeq() + 1, now, actor, event,
				hold == null ? null : hold.id(), hold == null ? null : hold.agentId(),
				hold == null ? null : hold.action(), hold == null ? null : hold.target(), amount, detail, null);
		String code = code(entry, head.historyCode());
		jdbc.sql("""
				insert into history (tenant_id, budget_id, seq, created_at, actor, event, hold_id, agent_id, action,
				                     target, amount, detail, code)
				values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""")
			.params(entry.tenantId(), budgetId, entry.seq(), now, actor, event, entry.holdId(), entry.agentId(),
					entry.action(), entry.target(), amount, detail, code)
			.update();
		jdbc.sql("update budget set history_seq = ?, history_code = ? where id = ?")
			.params(entry.seq(), code, budgetId)
			.update();
	}

	/** Newest first. Finds the text anywhere in who, what, the reason or the event. */
	List<Entry> search(Caller caller, String text, long before, int limit) {
		String pattern = "%" + text.strip().replaceAll("([\\\\%_])", "\\\\$1") + "%";
		return jdbc.sql("""
				select * from history where tenant_id = :tenant and id < :before
				and concat_ws(' ', actor, event, agent_id, action, target, detail, hold_id) ilike :pattern
				order by id desc limit :limit""")
			.param("tenant", caller.tenantId())
			.param("before", before)
			.param("pattern", pattern)
			.param("limit", limit)
			.query(Entry.class)
			.list();
	}

	// shortcut: reads the tenant's whole history on each check, start from a saved point once that is too slow
	Check check(Caller caller) {
		var heads = jdbc
			.sql("select id, name, tenant_id, history_seq, history_code from budget where tenant_id = ? order by name")
			.param(caller.tenantId())
			.query(Head.class)
			.list();
		long entries = 0;
		List<Problem> problems = new ArrayList<>();
		for (Head head : heads) {
			long seq = 0;
			String code = "";
			String problem = null;
			while (problem == null && seq < head.historySeq()) {
				var page = jdbc.sql("""
						select * from history where budget_id = ? and seq > ? and seq <= ? order by seq limit ?""")
					.params(head.id(), seq, head.historySeq(), PAGE)
					.query(Entry.class)
					.list();
				if (page.isEmpty()) {
					problem = "Entries after number %d are missing".formatted(seq);
				}
				for (Entry entry : page) {
					if (entry.seq() != seq + 1) {
						problem = "Entry %d is missing".formatted(seq + 1);
						break;
					}
					if (!same(code(entry, code), entry.code())) {
						problem = "Entry %d was changed".formatted(entry.seq());
						break;
					}
					seq = entry.seq();
					code = entry.code();
					entries++;
				}
			}
			if (problem == null && !code.equals(head.historyCode())) {
				problem = "The last entries were replaced";
			}
			if (problem != null) {
				problems.add(new Problem(head.id(), head.name(), problem));
			}
		}
		return new Check(entries, problems);
	}

	private static boolean same(String a, String b) {
		return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
	}

	private String code(Entry entry, String previous) {
		var text = new StringBuilder();
		Object[] fields = { previous, entry.tenantId(), entry.budgetId(), entry.seq(), entry.createdAt().toInstant(),
				entry.actor(), entry.event(), entry.holdId(), entry.agentId(), entry.action(), entry.target(),
				entry.amount(), entry.detail() };
		for (Object field : fields) {
			// With its length, so that text cannot move from one field to the next unnoticed.
			String value = String.valueOf(field);
			text.append(field == null ? "-" : value.length() + ":" + value);
		}
		try {
			Mac mac = Mac.getInstance("HmacSHA256");
			mac.init(key);
			return HexFormat.of().formatHex(mac.doFinal(text.toString().getBytes(StandardCharsets.UTF_8)));
		}
		catch (GeneralSecurityException e) {
			throw new IllegalStateException(e);
		}
	}

}

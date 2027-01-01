package dev.agenthold;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;

import dev.agenthold.Hold.Status;
import dev.agenthold.ProviderClient.Kind;
import dev.agenthold.ProviderClient.Transaction;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Compares our books with the provider's. The 10 second waits outlast any provider call still running. */
@Component
class Reconciler {

	private static final Logger log = LoggerFactory.getLogger(Reconciler.class);

	record Mismatch(UUID holdId, String detail) {
	}

	private record Unknown(UUID id, Status status, boolean giveUp) {
	}

	private final JdbcClient jdbc;

	private final HoldService holds;

	private final ProviderClient provider;

	/** Numbers to alert on: each should stay near zero. */
	private final AtomicLong unknownHolds;

	private final AtomicLong waitingInOutbox;

	private final AtomicLong mismatchCount;

	Reconciler(JdbcClient jdbc, HoldService holds, ProviderClient provider, MeterRegistry metrics) {
		this.unknownHolds = metrics.gauge("agenthold.holds.unknown", new AtomicLong());
		this.waitingInOutbox = metrics.gauge("agenthold.outbox.waiting", new AtomicLong());
		this.mismatchCount = metrics.gauge("agenthold.mismatches", new AtomicLong());
		this.jdbc = jdbc;
		this.holds = holds;
		this.provider = provider;
	}

	/** Settles UNKNOWN holds by asking the provider what happened. */
	@Scheduled(fixedDelay = 10_000)
	void resolveUnknown() {
		var unknown = jdbc.sql("""
				select id, status, updated_at < now() - interval '2 minutes' as give_up from hold
				where status in ('CAPTURE_UNKNOWN', 'REVERSAL_UNKNOWN') and updated_at < now() - interval '10 seconds'
				order by updated_at limit 100""").query(Unknown.class).list();
		for (Unknown hold : unknown) {
			Kind kind = hold.status() == Status.CAPTURE_UNKNOWN ? Kind.EXECUTE : Kind.REVERSE;
			boolean done = provider.transactions(hold.id()).stream().anyMatch(t -> t.kind() == kind);
			// A missing transaction may only be late, so wait before deciding that it never happened.
			if (done || hold.giveUp()) {
				holds.finish(hold.id(), done);
			}
		}
	}

	/** Queues PENDING holds again if their message was lost. Safe: PENDING means the provider was not called. */
	@Scheduled(fixedDelay = 30_000)
	void requeueStuck() {
		jdbc.sql("""
				with stuck as (
				    update hold set updated_at = now()
				    where status in ('CAPTURE_PENDING', 'REVERSAL_PENDING')
				      and updated_at < now() - interval '2 minutes'
				      and not exists (select 1 from outbox where hold_id = hold.id)
				    returning id)
				insert into outbox (hold_id) select id from stuck""").update();
	}

	/** Records settled holds that the provider sees differently. A person decides what to do about them. */
	// shortcut: reads the provider's whole history, page by date once it is too big for one response
	@Scheduled(fixedDelay = 60_000)
	void audit() {
		// Fetched before the holds: a hold that has not changed for 10 seconds was already settled by then.
		Map<UUID, List<Transaction>> theirs = provider.allTransactions()
			.stream()
			.collect(Collectors.groupingBy(Transaction::reference));
		var settled = jdbc.sql("""
				select * from hold where status not in ('CAPTURE_UNKNOWN', 'REVERSAL_UNKNOWN')
				and updated_at between now() - interval '1 day' and now() - interval '10 seconds'""")
			.query(Hold.class)
			.list();
		for (Hold hold : settled) {
			var found = theirs.getOrDefault(hold.id(), List.of());
			check(hold, found, Kind.EXECUTE, hold.status().account.equals("SPENT") || hold.status() == Status.REVERSED);
			check(hold, found, Kind.REVERSE, hold.status() == Status.REVERSED);
		}
	}

	@Scheduled(fixedDelay = 15_000)
	void measure() {
		unknownHolds.set(count("select count(*) from hold where status in ('CAPTURE_UNKNOWN', 'REVERSAL_UNKNOWN')"));
		waitingInOutbox.set(count("select count(*) from outbox"));
		mismatchCount.set(count("select count(*) from mismatch"));
	}

	private long count(String sql) {
		return jdbc.sql(sql).query(Long.class).single();
	}

	List<Mismatch> mismatches(Caller caller) {
		return jdbc.sql("""
				select m.* from mismatch m join hold h on h.id = m.hold_id
				where h.tenant_id = ? order by m.found_at desc limit 100""")
			.param(caller.tenantId())
			.query(Mismatch.class)
			.list();
	}

	private void check(Hold hold, List<Transaction> found, Kind kind, boolean expected) {
		var amounts = found.stream().filter(t -> t.kind() == kind).map(Transaction::amount).toList();
		var ours = expected ? List.of(hold.amount()) : List.<Long>of();
		if (!amounts.equals(ours)) {
			String detail = "%s while %s: we recorded %s, the provider has %s".formatted(kind, hold.status(), ours,
					amounts);
			int added = jdbc.sql("insert into mismatch (hold_id, detail) values (?, ?) on conflict do nothing")
				.params(hold.id(), detail)
				.update();
			if (added == 1) {
				log.warn("Mismatch on hold {}: {}", hold.id(), detail);
			}
		}
	}

}

package dev.agenthold;

import java.io.IOException;
import java.io.Writer;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/history")
class HistoryController {

	private static final int PAGE = 50;

	private static final int EXPORT_PAGE = 1_000;

	private final History history;

	private final HoldService holds;

	HistoryController(History history, HoldService holds) {
		this.history = history;
		this.holds = holds;
	}

	@GetMapping
	List<History.Entry> search(@RequestParam(defaultValue = "") String q,
			@RequestParam(defaultValue = "" + Long.MAX_VALUE) long before) {
		return history.search(Caller.current(), q, before, PAGE);
	}

	@GetMapping("/check")
	History.Check check() {
		return history.check(Caller.current());
	}

	@GetMapping("/export")
	void export(@RequestParam(defaultValue = "") String q, HttpServletResponse response) throws IOException {
		Caller caller = Caller.current();
		response.setContentType("text/csv;charset=UTF-8");
		response.setHeader("Content-Disposition", "attachment; filename=\"agenthold-history.csv\"");
		Map<UUID, Budget> budgets = holds.allBudgets(caller)
			.stream()
			.collect(Collectors.toMap(Budget::id, budget -> budget));
		Writer out = response.getWriter();
		out.write('\uFEFF'); // Tells Excel that this is UTF-8.
		write(out, "time", "who", "event", "amount", "currency", "agent", "action", "target", "detail", "budget",
				"hold", "entry", "code");
		long before = Long.MAX_VALUE;
		List<History.Entry> page;
		do {
			page = history.search(caller, q, before, EXPORT_PAGE);
			for (var entry : page) {
				Budget budget = budgets.get(entry.budgetId());
				// Made while this export was running.
				if (budget == null) {
					budget = holds.budget(caller, entry.budgetId());
					budgets.put(budget.id(), budget);
				}
				write(out, entry.createdAt().toInstant(), entry.actor() == null ? "AgentHold" : entry.actor(),
						entry.event(),
						entry.amount() == null ? null : Money.major(entry.amount(), budget.currency()).toPlainString(),
						budget.currency(), entry.agentId(), entry.action(), entry.target(), entry.detail(),
						budget.name(), entry.holdId(), entry.seq(), entry.code());
				before = entry.id();
			}
		}
		while (page.size() == EXPORT_PAGE);
	}

	private static void write(Writer out, Object... cells) throws IOException {
		out.write(Stream.of(cells).map(HistoryController::cell).collect(Collectors.joining(",", "", "\r\n")));
	}

	/** Agents write some of this text, so it must not run as a formula in the reader's spreadsheet. */
	static String cell(Object value) {
		String text = value == null ? "" : value.toString();
		if (!text.isEmpty() && "=+-@\t\r\n".indexOf(text.charAt(0)) >= 0) {
			text = "'" + text;
		}
		return "\"" + text.replace("\"", "\"\"") + "\"";
	}

}

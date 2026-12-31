package dev.agenthold;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Safe to run on several instances at once: each hold can only leave AUTHORIZED once. */
@Component
class ExpiryJob {

	private final HoldService holds;

	ExpiryJob(HoldService holds) {
		this.holds = holds;
	}

	@Scheduled(fixedDelay = 10_000)
	void releaseOverdueHolds() {
		// One transaction per hold, so the sweep never locks several budgets together.
		holds.overdueHolds().forEach(holds::expire);
	}

}

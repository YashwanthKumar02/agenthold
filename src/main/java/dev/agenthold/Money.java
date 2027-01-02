package dev.agenthold;

import java.math.BigDecimal;
import java.util.Currency;
import java.util.Locale;

/** Turns minor units into the amounts people read. */
class Money {

	static BigDecimal major(long minorUnits, String currency) {
		return BigDecimal.valueOf(minorUnits, digits(currency));
	}

	static String text(long minorUnits, String currency) {
		return String.format(Locale.ROOT, "%s %,." + digits(currency) + "f", currency, major(minorUnits, currency));
	}

	private static int digits(String currency) {
		try {
			return Math.max(0, Currency.getInstance(currency).getDefaultFractionDigits());
		}
		catch (IllegalArgumentException e) {
			return 2; // Budgets accept any three letters.
		}
	}

}

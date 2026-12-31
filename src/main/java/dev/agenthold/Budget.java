package dev.agenthold;

import java.util.UUID;

public record Budget(UUID id, String name, String currency, long available, long held, long spent) {
}

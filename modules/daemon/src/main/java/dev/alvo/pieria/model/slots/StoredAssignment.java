package dev.alvo.pieria.model.slots;

/** An assignment row; {@code pending} rows take effect on the next restart. */
public record StoredAssignment(ModelAssignment assignment, boolean pending) {
}

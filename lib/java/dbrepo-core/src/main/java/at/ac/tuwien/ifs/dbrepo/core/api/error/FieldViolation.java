package at.ac.tuwien.ifs.dbrepo.core.api.error;

/** A public request field and its constraint. Never include the rejected value. */
public record FieldViolation(String field, String reason) {}

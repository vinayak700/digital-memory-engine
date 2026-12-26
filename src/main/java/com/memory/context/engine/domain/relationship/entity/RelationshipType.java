package com.memory.context.engine.domain.relationship.entity;

public enum RelationshipType {
    RELATED_TO,
    CAUSED_BY,
    MITIGATES,
    RESOLVES,
    FOLLOWED_BY,
    SUPPORTS,
    EXTENDS,
    DEPENDS_ON,
    CONTRADICTS,
    SUPERSEDES,
    REVISITS,
    DUPLICATE_OF,
    AUTO_LINKED;

    public double graphWeight() {
        return switch (this) {
            case CAUSED_BY, MITIGATES, RESOLVES, SUPERSEDES, CONTRADICTS -> 1.4;
            case SUPPORTS, EXTENDS, DEPENDS_ON, DUPLICATE_OF -> 1.2;
            case REVISITS, FOLLOWED_BY -> 1.05;
            case RELATED_TO, AUTO_LINKED -> 0.9;
        };
    }

    public static RelationshipType fromStringSafe(String raw) {
        if (raw == null || raw.isBlank()) {
            return RELATED_TO;
        }
        String normalized = raw.trim().toUpperCase().replace('-', '_').replace(' ', '_');
        try {
            return RelationshipType.valueOf(normalized);
        } catch (IllegalArgumentException e) {
            return RELATED_TO;
        }
    }
}

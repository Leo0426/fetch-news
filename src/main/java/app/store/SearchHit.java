package app.store;

public record SearchHit(StoredItem item, String description, String summary, long id, boolean read, boolean saved) {}

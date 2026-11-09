package ru.shortener.core;

import java.util.Map;
import java.util.Set;
import java.util.UUID;

public record LinkState(Set<UUID> owners, Map<String, Link> active, Map<String, RetiredLink> retired) {
    public LinkState {
        owners = Set.copyOf(owners);
        active = Map.copyOf(active);
        retired = Map.copyOf(retired);

        for (var entry : active.entrySet()) {
            Link link = entry.getValue();
            if (!entry.getKey().equals(link.code()) || !owners.contains(link.owner()) || link.remaining() == 0
                    || retired.containsKey(link.code())) {
                throw new IllegalArgumentException("Некорректная активная ссылка: " + entry.getKey());
            }
        }
        for (var entry : retired.entrySet()) {
            RetiredLink link = entry.getValue();
            if (!entry.getKey().equals(link.code()) || !owners.contains(link.owner())) {
                throw new IllegalArgumentException("Некорректная неактивная ссылка: " + entry.getKey());
            }
        }
    }

    public static LinkState empty() {
        return new LinkState(Set.of(), Map.of(), Map.of());
    }
}

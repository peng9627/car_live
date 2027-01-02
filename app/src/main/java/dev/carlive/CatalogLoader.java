package dev.carlive;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

/** 目录、缓存与观察者只在主线程访问。后台任务只能交付本轮查询的结果。 */
final class CatalogLoader<E, I> {
    private final Executor worker, main;
    private final Supplier<List<E>> query;
    private final Function<E, I> loadIcon;
    private final Consumer<List<E>> publish;
    private final Runnable iconsChanged;
    private final int capacity;
    private final LinkedHashMap<E, I> icons = new LinkedHashMap<>(16, .75f, true);
    private final Set<E> pending = new HashSet<>();
    private Set<E> current = Collections.emptySet();
    private volatile long generation;

    CatalogLoader(Executor worker, Executor main, Supplier<List<E>> query, Function<E, I> loadIcon,
                  Consumer<List<E>> publish, Runnable iconsChanged, int capacity) {
        this.worker = worker;
        this.main = main;
        this.query = query;
        this.loadIcon = loadIcon;
        this.publish = publish;
        this.iconsChanged = iconsChanged;
        this.capacity = capacity;
    }

    void invalidate(Predicate<E> stale) {
        generation++;
        pending.clear();
        icons.keySet().removeIf(stale);
    }

    void refresh() {
        long request = ++generation;
        pending.clear();
        worker.execute(() -> {
            if (request != generation) return;
            List<E> result = query.get();
            if (request != generation) return;
            List<E> snapshot = result == null ? null : Collections.unmodifiableList(new ArrayList<>(result));
            Set<E> entries = snapshot == null ? null : new HashSet<>(snapshot);
            main.execute(() -> {
                if (request != generation) return;
                // 系统临时拒绝查询时保留已显示的列表。
                if (entries != null) {
                    current = entries;
                    icons.entrySet().removeIf(item -> item.getValue() == null || !entries.contains(item.getKey()));
                }
                publish.accept(snapshot);
            });
        });
    }

    I icon(E entry) {
        // null 也要缓存，资源损坏时避免每次重绘都重试。
        if (icons.containsKey(entry)) return icons.get(entry);
        if (!current.contains(entry) || pending.size() >= 32 || !pending.add(entry)) return null;
        long request = generation;
        worker.execute(() -> {
            if (request != generation) return;
            I icon = loadIcon.apply(entry);
            main.execute(() -> {
                if (request != generation) return;
                pending.remove(entry);
                if (!current.contains(entry)) return;
                icons.put(entry, icon);
                if (icons.size() > capacity) icons.remove(icons.keySet().iterator().next());
                iconsChanged.run();
            });
        });
        return null;
    }
}

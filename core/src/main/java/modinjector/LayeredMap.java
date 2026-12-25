package modinjector;

import java.util.AbstractMap;
import java.util.AbstractSet;
import java.util.Collections;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

/** Adds entries to a map that other threads are reading: the original stays untouched. */
public final class LayeredMap<K, V> extends AbstractMap<K, V> {

	public volatile Map<K, V> base;
	public final Map<K, V> added = new ConcurrentHashMap<>();

	public LayeredMap(Map<K, V> base) {
		this.base = base;
	}

	@Override
	public V get(Object key) {
		V value = base.get(key);
		return value != null || key == null ? value : added.get(key);
	}

	@Override
	public boolean containsKey(Object key) {
		return get(key) != null;
	}

	@Override
	public V put(K key, V value) {
		V old = get(key);
		if (old != value) added.put(key, value);
		return old;
	}

	@Override
	public void clear() {
		base = Collections.emptyMap();
		added.clear();
	}

	@Override
	public Set<Entry<K, V>> entrySet() {
		return new AbstractSet<>() {
			@Override
			public Iterator<Entry<K, V>> iterator() {
				return Stream.concat(base.entrySet().stream(), added.entrySet().stream()).iterator();
			}

			@Override
			public int size() {
				return base.size() + added.size();
			}
		};
	}
}

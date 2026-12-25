package modinjector;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import it.unimi.dsi.fastutil.objects.AbstractObjectSet;
import it.unimi.dsi.fastutil.objects.AbstractReference2IntMap;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import it.unimi.dsi.fastutil.objects.ObjectIterators;
import it.unimi.dsi.fastutil.objects.ObjectSet;
import it.unimi.dsi.fastutil.objects.Reference2IntMap;
import it.unimi.dsi.fastutil.objects.Reference2IntMaps;

/** The same as {@link LayeredMap}, for numeric ids. */
public final class LayeredIds<K> extends AbstractReference2IntMap<K> {

	public volatile Reference2IntMap<K> base;
	public final Map<K, Integer> added = new ConcurrentHashMap<>();

	public LayeredIds(Reference2IntMap<K> base) {
		this.base = base;
		defaultReturnValue(base.defaultReturnValue());
	}

	@Override
	public int getInt(Object key) {
		if (key == null || base.containsKey(key)) return base.getInt(key);
		return added.getOrDefault(key, defaultReturnValue());
	}

	@Override
	public boolean containsKey(Object key) {
		return base.containsKey(key) || key != null && added.containsKey(key);
	}

	@Override
	public int put(K key, int value) {
		int old = getInt(key);
		if (old != value) added.put(key, value);
		return old;
	}

	@Override
	public void clear() {
		base = Reference2IntMaps.emptyMap();
		added.clear();
	}

	@Override
	public int size() {
		return base.size() + added.size();
	}

	@Override
	public ObjectSet<Entry<K>> reference2IntEntrySet() {
		return new AbstractObjectSet<>() {
			@Override
			public ObjectIterator<Entry<K>> iterator() {
				return ObjectIterators.concat(base.reference2IntEntrySet().iterator(), ObjectIterators.asObjectIterator(
						added.entrySet().stream().map(e -> (Entry<K>) new BasicEntry<>(e.getKey(), (int) e.getValue())).iterator()));
			}

			@Override
			public int size() {
				return LayeredIds.this.size();
			}
		};
	}
}

package modinjector;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodType;
import java.lang.ref.PhantomReference;
import java.lang.ref.Reference;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import static modinjector.Environment.trusted;

/**
 * Values of the fields added by mixins, for every object that has them.
 * A value may refer to its own object, and an ordinary weak map would never release such an object. So records that
 * have not been used for a long time are held through a FinalReference for a while: the garbage collector tells when
 * nobody else needs the values, and then the WeakReference shows whether the object is alive. This adds no pauses.
 */
final class FieldStorage {

	/** Milliseconds between checks of unused records, each one advances the clock by one. */
	private static final long CHECK_INTERVAL = 60_000;
	/** Milliseconds to wait for the garbage collector before looking at the time again. */
	private static final long QUEUE_TIMEOUT = 5_000;
	/** Ticks of the clock between checks of a record. The interval doubles every time the record turns out to be in use. */
	private static final int MIN_INTERVAL = 2, MAX_INTERVAL = 64;
	/** How many objects one check may visit, so that it does not take long. */
	private static final int CHECK_BUDGET = 200_000;
	/** Limits of the search for an object among everything its values refer to: visited objects and objects waiting for a visit. */
	private static final int MAX_SEEN = 10_000, MAX_QUEUED = 100_000;

	/** identityHashCode -> records of the objects with this hash. The arrays are never changed, only replaced. */
	private static final Map<Integer, Record[]> records = new ConcurrentHashMap<>();
	private static final ReferenceQueue<Object> queue = new ReferenceQueue<>();
	/** Record.probe -> its record. */
	private static final Map<Reference<?>, Record> probes = new ConcurrentHashMap<>();
	/** Offsets of all fields with objects, only the cleaner uses them. */
	private static final Map<Class<?>, long[]> referenceOffsets = new HashMap<>();
	private static volatile int clock;

	/** Tells that the object is gone. */
	private static final class Key extends PhantomReference<Object> {

		final Integer hash;

		Key(Object object, Integer hash) {
			super(object, queue);
			this.hash = hash;
		}
	}

	/** Everything except key is guarded by the record itself. */
	private static final class Record {

		final Reference<Object> key;
		/** null while the record is being checked, then the values are in probe. */
		FieldValues values = new FieldValues();
		Reference<?> probe;
		/** The object, while its record is being checked. */
		Reference<?> object;
		int lastAccess = clock, interval = MIN_INTERVAL;
		boolean isUsed = true;

		Record(Object object, Integer hash) {
			key = new Key(object, hash);
		}

		synchronized FieldValues use() {
			lastAccess = clock;
			isUsed = true;
			if (values == null) restore();
			return values;
		}

		/** The values, even if the record is being checked right now. ZGC may return null for a moment. */
		@SuppressWarnings("unchecked")
		synchronized FieldValues peek() {
			FieldValues result = values;
			while (result == null && (result = (FieldValues) probe.get()) == null) Thread.onSpinWait();
			return result;
		}

		private void restore() {
			values = peek();
			probes.remove(probe);
			probe = object = null;
		}

		private void checkLater() {
			interval = Math.min(interval * 2, MAX_INTERVAL);
		}

		/** Releases the values if they have not been used for a long time and refer to their own object. Returns the number of visited objects. */
		int check() throws Throwable {
			FieldValues checked;
			synchronized (this) {
				if (values == null || clock - lastAccess < interval) return 0;
				checked = values;
				lastAccess = clock;
				isUsed = false;
			}

			Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
			Object self = findSelf(key, checked, seen);
			synchronized (this) {
				if (self == null) checkLater();
				else if (!isUsed && values != null) release(self);
			}
			return seen.size();
		}

		private void release(Object self) throws Throwable {
			MethodType constructor = MethodType.methodType(void.class, Object.class, ReferenceQueue.class);
			probe = (Reference<?>) trusted.findConstructor(Class.forName("java.lang.ref.FinalReference"), constructor).invoke((Object) values, queue);
			probes.put(probe, this);
			object = new WeakReference<>(self);
			values = null;
		}

		/** Only the record itself still refers to the values. If the object is alive, they are needed. */
		synchronized void probeCleared(Reference<?> cleared) {
			if (probe != cleared) return;
			if (object.get() != null) {
				restore();
				checkLater();
			} else { // a FinalReference is not cleared by itself, and through the values it would keep the object forever
				values = new FieldValues();
				probe = object = null;
			}
		}
	}

	static FieldValues values(Object self) {
		if (self instanceof FieldCarrier carrier) return values(carrier);
		Integer hash = System.identityHashCode(self);
		Record record = find(records.get(hash), self);
		if (record == null) record = find(records.compute(hash, (k, bucket) -> withRecord(bucket, hash, self)), self);
		return record.use();
	}

	private static FieldValues values(FieldCarrier carrier) {
		Object values = carrier.injector$getValues();
		if (values == null) {
			synchronized (carrier) {
				values = carrier.injector$getValues();
				if (values == null) carrier.injector$setValues(values = new FieldValues());
			}
		}
		return (FieldValues) values;
	}

	private static Record[] withRecord(Record[] bucket, Integer hash, Object self) {
		if (find(bucket, self) != null) return bucket; // another thread was faster
		Record added = new Record(self, hash);
		if (bucket == null) return new Record[] {added};
		Record[] result = Arrays.copyOf(bucket, bucket.length + 1);
		result[bucket.length] = added;
		return result;
	}

	private static Record find(Record[] bucket, Object self) {
		if (bucket != null) for (Record record : bucket) if (record.key.refersTo(self)) return record;
		return null;
	}

	/** Runs in its own thread as long as the game does. */
	static void clean() {
		long last = System.currentTimeMillis();
		while (true) {
			try {
				Reference<?> reference = queue.remove(QUEUE_TIMEOUT);
				if (reference != null) process(reference);
				if (System.currentTimeMillis() - last < CHECK_INTERVAL) continue;
				last = System.currentTimeMillis();
				checkRecords();
			} catch (Throwable e) {
				e.printStackTrace();
			}
		}
	}

	private static void process(Reference<?> reference) {
		if (reference instanceof Key key) { // the object is gone
			records.compute(key.hash, (hash, bucket) -> {
				if (bucket.length == 1) return null;
				return Arrays.stream(bucket).filter(record -> record.key != key).toArray(Record[]::new);
			});
			return;
		}
		Record record = probes.remove(reference);
		if (record != null) record.probeCleared(reference);
	}

	static void checkRecords() throws Throwable {
		clock++;
		int budget = CHECK_BUDGET;
		for (Record[] bucket : records.values()) {
			for (Record record : bucket) if (budget > 0) budget -= record.check();
		}
	}

	/** Searches for the object of a record among everything its values refer to. null - they do not refer to it. */
	private static Object findSelf(Reference<Object> key, FieldValues values, Set<Object> seen) throws Throwable {
		Class<?> unsafeClass = Class.forName("jdk.internal.misc.Unsafe");
		Object unsafe = trusted.findStatic(unsafeClass, "getUnsafe", MethodType.methodType(unsafeClass)).invoke();
		MethodType getterType = MethodType.methodType(Object.class, Object.class, long.class);
		MethodHandle getReference = trusted.findVirtual(unsafeClass, "getReference", getterType).bindTo(unsafe);

		Deque<Object> next = new ArrayDeque<>(values.all());
		while (!next.isEmpty() && seen.size() < MAX_SEEN && next.size() < MAX_QUEUED) {
			Object object = next.poll();
			if (isLeaf(object) || !seen.add(object)) continue;
			if (key.refersTo(object)) return object;

			Record other = find(records.get(System.identityHashCode(object)), object);
			if (other != null) next.addAll(other.peek().all());
			if (object instanceof Object[] array) {
				for (Object element : array) if (element != null) next.add(element);
				continue;
			}
			for (long offset : referenceOffsets(object.getClass(), unsafeClass, unsafe)) {
				Object value = (Object) getReference.invoke(object, offset);
				if (value != null) next.add(value);
			}
		}
		return null;
	}

	/** Objects that can't lead to the searched one or do not keep it alive. */
	private static boolean isLeaf(Object object) {
		return object instanceof String || object instanceof Number || object instanceof Boolean
				|| object instanceof Class || object instanceof Reference;
	}

	private static long[] referenceOffsets(Class<?> type, Class<?> unsafeClass, Object unsafe) throws Throwable {
		long[] known = referenceOffsets.get(type);
		if (known != null) return known;

		MethodHandle getFields = trusted.findVirtual(Class.class, "getDeclaredFields0", MethodType.methodType(Field[].class, boolean.class));
		MethodHandle getOffset = trusted.findVirtual(unsafeClass, "objectFieldOffset", MethodType.methodType(long.class, Field.class)).bindTo(unsafe);
		List<Long> found = new ArrayList<>();
		for (Class<?> c = type; c != null; c = c.getSuperclass()) {
			for (Field field : (Field[]) getFields.invoke(c, false)) {
				if (!Modifier.isStatic(field.getModifiers()) && !field.getType().isPrimitive()) found.add((long) getOffset.invoke(field));
			}
		}
		long[] offsets = found.stream().mapToLong(Long::longValue).toArray();
		referenceOffsets.put(type, offsets);
		return offsets;
	}
}

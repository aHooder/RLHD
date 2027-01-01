package rs117.hd.api;

import java.awt.Color;
import java.lang.reflect.Array;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Copies plain API data. Engine objects require a command-specific copy/lifetime contract. */
final class ApiData {
	private ApiData() {}

	static Map<String, Object> copy(Map<String, Object> data) {
		@SuppressWarnings("unchecked")
		Map<String, Object> copy = (Map<String, Object>) copy(data, new IdentityHashMap<>(), 0);
		return copy;
	}

	private static Object copy(Object value, IdentityHashMap<Object, Object> copies, int depth) {
		if (value == null)
			return null;
		Class<?> type = value.getClass();
		// Do not accept arbitrary Number/Color subclasses: they can be mutable.
		if (type == String.class || type == Boolean.class || type == Character.class ||
			type == Byte.class || type == Short.class || type == Integer.class || type == Long.class ||
			type == Float.class || type == Double.class || type == Color.class)
			return value;
		Object existing = copies.get(value);
		if (existing != null)
			return existing;
		if (depth >= 64)
			throw new IllegalArgumentException("API data is nested too deeply to copy");
		if (value instanceof Map) {
			Map<?, ?> source = (Map<?, ?>) value;
			Map<String, Object> result = new LinkedHashMap<>();
			copies.put(value, result);
			for (Map.Entry<?, ?> entry : source.entrySet()) {
				if (!(entry.getKey() instanceof String))
					throw new IllegalArgumentException("Copied API maps require String keys");
				result.put((String) entry.getKey(), copy(entry.getValue(), copies, depth + 1));
			}
			return result;
		}
		if (value instanceof List) {
			List<?> source = (List<?>) value;
			List<Object> result = new ArrayList<>(source.size());
			copies.put(value, result);
			for (Object element : source)
				result.add(copy(element, copies, depth + 1));
			return result;
		}
		if (type.isArray()) {
			int length = Array.getLength(value);
			Class<?> component = type.getComponentType();
			Object result = Array.newInstance(component, length);
			copies.put(value, result);
			if (component.isPrimitive()) {
				System.arraycopy(value, 0, result, 0, length);
			} else {
				for (int i = 0; i < length; i++) {
					Object element = copy(Array.get(value, i), copies, depth + 1);
					if (element != null && !component.isInstance(element))
						throw new IllegalArgumentException("Copied element does not fit API array type " + type.getTypeName());
					Array.set(result, i, element);
				}
			}
			return result;
		}
		throw new IllegalArgumentException("No API copy implementation for " + type.getTypeName());
	}
}

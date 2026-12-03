package de.champonthis.ghs.server.util;

import java.io.IOException;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import com.google.gson.Gson;
import com.google.gson.TypeAdapter;
import com.google.gson.TypeAdapterFactory;
import com.google.gson.reflect.TypeToken;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonWriter;

/**
 * Validates on serialization that fields annotated with {@link Required} are
 * not null and contain no null items.
 */
public class RequiredTypeAdapterFactory implements TypeAdapterFactory {

	private static final String MODEL_PACKAGE = "de.champonthis.ghs.server.";

	private final Map<Class<?>, List<Field>> requiredFields = new ConcurrentHashMap<>();

	@Override
	public <T> TypeAdapter<T> create(Gson gson, TypeToken<T> type) {
		// only model classes carry required fields, all other types are serialized unchanged
		if (!type.getRawType().getName().startsWith(MODEL_PACKAGE)) {
			return null;
		}

		final TypeAdapter<T> delegate = gson.getDelegateAdapter(this, type);

		return new TypeAdapter<T>() {
			@Override
			public void write(JsonWriter out, T value) throws IOException {
				if (value != null) {
					for (Field field : requiredFields(value.getClass())) {
						validateNullValue(value, field);
					}
				}
				delegate.write(out, value);
			}

			@Override
			public T read(JsonReader in) throws IOException {
				return delegate.read(in);
			}
		};
	}

	private List<Field> requiredFields(Class<?> type) {
		return requiredFields.computeIfAbsent(type, key -> {
			List<Field> fields = new ArrayList<>();
			for (Field field : key.getDeclaredFields()) {
				if (field.isAnnotationPresent(Required.class)) {
					field.setAccessible(true);
					fields.add(field);
				}
			}
			return fields;
		});
	}

	private static void validateNullValue(Object value, Field field) {
		Object fieldValue;
		try {
			fieldValue = field.get(value);
		} catch (IllegalArgumentException | IllegalAccessException e) {
			throw new IllegalArgumentException(e);
		}
		if (fieldValue == null) {
			throw new IllegalArgumentException(field.getName() + " is null (" + field.getType().getSimpleName() + ")");
		}
		if (fieldValue instanceof List<?> list && list.contains(null)) {
			throw new IllegalArgumentException(
					field.getName() + " has null item (" + field.getType().getSimpleName() + ")");
		}
	}

}

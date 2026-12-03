package de.champonthis.ghs.server.util;

import java.io.IOException;
import java.util.EnumMap;
import java.util.Locale;
import java.util.Map;
import java.util.Map.Entry;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.TypeAdapter;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import com.google.gson.stream.JsonWriter;

import de.champonthis.ghs.server.model.LootType;

/**
 * Loot amounts as JSON object with lower case loot types as keys, invalid
 * amounts are read as 0.
 */
public class LootMapAdapter extends TypeAdapter<Map<LootType, Integer>> {

	@Override
	public void write(JsonWriter out, Map<LootType, Integer> loot) throws IOException {
		out.beginObject();
		if (loot != null) {
			for (Entry<LootType, Integer> entry : loot.entrySet()) {
				out.name(entry.getKey().name().toLowerCase(Locale.ROOT));
				out.value(entry.getValue() != null ? entry.getValue() : 0);
			}
		}
		out.endObject();
	}

	@Override
	public Map<LootType, Integer> read(JsonReader in) throws IOException {
		// enum map: same entries always serialize in the same order
		Map<LootType, Integer> loot = new EnumMap<>(LootType.class);
		if (in.peek() == JsonToken.NULL) {
			in.nextNull();
			return loot;
		}
		JsonObject json = JsonParser.parseReader(in).getAsJsonObject();
		for (String key : json.keySet()) {
			loot.put(LootType.valueOf(key.toUpperCase(Locale.ROOT)), amount(json.get(key)));
		}
		return loot;
	}

	private static int amount(JsonElement value) {
		if (!value.isJsonPrimitive()) {
			return 0;
		}
		try {
			return value.getAsInt();
		} catch (NumberFormatException e) {
			return 0;
		}
	}

}

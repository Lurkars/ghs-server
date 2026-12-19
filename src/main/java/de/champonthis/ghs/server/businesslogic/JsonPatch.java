package de.champonthis.ghs.server.businesslogic;

import java.util.ArrayList;
import java.util.List;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

/**
 * Applies the test, add, remove and replace operations of a JSON Patch (RFC
 * 6902) atomically: the document is only changed if every operation succeeds.
 */
public final class JsonPatch {

	public static class JsonPatchException extends Exception {

		private static final long serialVersionUID = 1L;

		public JsonPatchException(String message) {
			super(message);
		}
	}

	// far more than a change of a client needs, clients send larger changes as whole game
	public static final int MAX_OPERATIONS = 10000;

	private JsonPatch() {
	}

	public static JsonElement apply(JsonElement document, JsonArray patch) throws JsonPatchException {
		return applyInPlace(document.deepCopy(), patch);
	}

	public static JsonElement applyInPlace(JsonElement document, JsonArray patch) throws JsonPatchException {
		JsonObject root = new JsonObject();
		root.add("root", document);
		for (JsonElement element : patch) {
			if (!element.isJsonObject()) {
				throw new JsonPatchException("invalid operation");
			}
			JsonObject operation = element.getAsJsonObject();
			String op = string(operation, "op");
			String path = string(operation, "path");
			List<String> tokens = tokens(path);
			tokens.add(0, "root");
			String key = tokens.remove(tokens.size() - 1);
			JsonElement parent = root;
			for (String token : tokens) {
				parent = child(parent, token, path);
			}
			JsonElement value = operation.get("value");
			if (!op.equals("remove") && value == null) {
				throw new JsonPatchException("value missing: " + path);
			}
			if (parent.isJsonObject()) {
				JsonObject object = parent.getAsJsonObject();
				switch (op) {
					case "test" -> {
						if (!object.has(key) || !object.get(key).equals(value)) {
							throw new JsonPatchException("test failed: " + path);
						}
					}
					case "add" -> object.add(key, value.deepCopy());
					case "replace" -> {
						if (!object.has(key)) {
							throw new JsonPatchException("path not found: " + path);
						}
						object.add(key, value.deepCopy());
					}
					case "remove" -> {
						if (object.remove(key) == null) {
							throw new JsonPatchException("path not found: " + path);
						}
					}
					default -> throw new JsonPatchException("unsupported operation: " + op);
				}
			} else if (parent.isJsonArray()) {
				JsonArray array = parent.getAsJsonArray();
				int index = index(array, key, path);
				boolean exists = index < array.size();
				switch (op) {
					case "test" -> {
						if (!exists || !array.get(index).equals(value)) {
							throw new JsonPatchException("test failed: " + path);
						}
					}
					case "add" -> array.asList().add(index, value.deepCopy());
					case "replace" -> {
						if (!exists) {
							throw new JsonPatchException("path not found: " + path);
						}
						array.set(index, value.deepCopy());
					}
					case "remove" -> {
						if (!exists) {
							throw new JsonPatchException("path not found: " + path);
						}
						array.remove(index);
					}
					default -> throw new JsonPatchException("unsupported operation: " + op);
				}
			} else {
				throw new JsonPatchException("path not found: " + path);
			}
		}
		return root.get("root");
	}

	private static String string(JsonObject operation, String key) throws JsonPatchException {
		JsonElement value = operation.get(key);
		if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) {
			throw new JsonPatchException("'" + key + "' missing");
		}
		return value.getAsString();
	}

	private static List<String> tokens(String path) throws JsonPatchException {
		List<String> tokens = new ArrayList<>();
		if (path.isEmpty()) {
			return tokens;
		}
		if (!path.startsWith("/")) {
			throw new JsonPatchException("invalid path: " + path);
		}
		for (String token : path.substring(1).split("/", -1)) {
			tokens.add(token.replace("~1", "/").replace("~0", "~"));
		}
		return tokens;
	}

	private static JsonElement child(JsonElement parent, String token, String path) throws JsonPatchException {
		if (parent.isJsonObject() && parent.getAsJsonObject().has(token)) {
			return parent.getAsJsonObject().get(token);
		}
		if (parent.isJsonArray()) {
			JsonArray array = parent.getAsJsonArray();
			int index = index(array, token, path);
			if (index < array.size()) {
				return array.get(index);
			}
		}
		throw new JsonPatchException("path not found: " + path);
	}

	private static int index(JsonArray array, String token, String path) throws JsonPatchException {
		if (token.equals("-")) {
			return array.size();
		}
		if (!token.matches("0|[1-9][0-9]{0,8}")) {
			throw new JsonPatchException("invalid index: " + path);
		}
		int index = Integer.parseInt(token);
		if (index > array.size()) {
			throw new JsonPatchException("invalid index: " + path);
		}
		return index;
	}
}

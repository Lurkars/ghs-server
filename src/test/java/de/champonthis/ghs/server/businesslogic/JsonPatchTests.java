package de.champonthis.ghs.server.businesslogic;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonParser;

import de.champonthis.ghs.server.businesslogic.JsonPatch.JsonPatchException;

class JsonPatchTests {

	private static final String DOCUMENT = """
			{"round": 1, "a/b": {"~c": 1}, "items": [{"id": "x", "health": 5}, {"id": "y", "health": 7}]}
			""";

	private JsonElement apply(String patch) throws JsonPatchException {
		return JsonPatch.apply(JsonParser.parseString(DOCUMENT), JsonParser.parseString(patch).getAsJsonArray());
	}

	@Test
	void appliesOperationsInOrder() throws Exception {
		JsonElement result = apply("""
				[
				  {"op": "test", "path": "/items/1/id", "value": "y"},
				  {"op": "test", "path": "/items/1/health", "value": 7.0},
				  {"op": "replace", "path": "/items/1/health", "value": 6},
				  {"op": "remove", "path": "/items/0"},
				  {"op": "add", "path": "/items/-", "value": {"id": "z"}},
				  {"op": "add", "path": "/items/0", "value": {"id": "w"}},
				  {"op": "add", "path": "/marker", "value": "a"},
				  {"op": "remove", "path": "/round"},
				  {"op": "replace", "path": "/a~1b/~0c", "value": 2}
				]
				""");
		assertThat(result).isEqualTo(JsonParser.parseString("""
				{"a/b": {"~c": 2}, "items": [{"id": "w"}, {"id": "y", "health": 6}, {"id": "z"}], "marker": "a"}
				"""));
	}

	@Test
	void changesNothingIfAnOperationFails() throws Exception {
		JsonElement document = JsonParser.parseString(DOCUMENT);
		JsonArray patch = JsonParser.parseString("""
				[{"op": "replace", "path": "/round", "value": 2}, {"op": "test", "path": "/items/0/health", "value": 4}]
				""").getAsJsonArray();
		assertThatThrownBy(() -> JsonPatch.apply(document, patch)).isInstanceOf(JsonPatchException.class);
		assertThat(document.getAsJsonObject().get("round").getAsInt()).isEqualTo(1);
	}

	@Test
	void failsOnMissingPathsAndInvalidOperations() {
		assertThatThrownBy(() -> apply("[{\"op\": \"replace\", \"path\": \"/missing\", \"value\": 1}]"))
				.isInstanceOf(JsonPatchException.class);
		assertThatThrownBy(() -> apply("[{\"op\": \"remove\", \"path\": \"/items/2\"}]"))
				.isInstanceOf(JsonPatchException.class);
		assertThatThrownBy(() -> apply("[{\"op\": \"add\", \"path\": \"/missing/key\", \"value\": 1}]"))
				.isInstanceOf(JsonPatchException.class);
		assertThatThrownBy(() -> apply("[{\"op\": \"move\", \"path\": \"/round\", \"from\": \"/items\"}]"))
				.isInstanceOf(JsonPatchException.class);
		assertThatThrownBy(() -> apply("[{\"op\": \"test\", \"path\": \"/items/01\", \"value\": 1}]"))
				.isInstanceOf(JsonPatchException.class);
		assertThatThrownBy(() -> apply("[{\"op\": \"replace\", \"path\": \"/round\"}]"))
				.isInstanceOf(JsonPatchException.class);
	}
}

package de.champonthis.ghs.server.controller;

import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.Optional;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.util.StreamUtils;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import de.champonthis.ghs.server.businesslogic.AccessGuard;
import de.champonthis.ghs.server.businesslogic.Manager;
import de.champonthis.ghs.server.businesslogic.Manager.GameTooLargeException;
import de.champonthis.ghs.server.businesslogic.PermissionChecks;
import de.champonthis.ghs.server.model.GameCharacterModel;
import de.champonthis.ghs.server.model.GameModel;
import de.champonthis.ghs.server.model.GameState;
import de.champonthis.ghs.server.model.Identifier;
import de.champonthis.ghs.server.model.Permissions;
import de.champonthis.ghs.server.socket.MessageHandler;
import jakarta.servlet.http.HttpServletRequest;

@RestController
@RequestMapping("game")
@CrossOrigin(origins = "*")
public class GameController {

	private final Manager manager;
	private final AccessGuard accessGuard;
	private final Gson gson;
	private final MessageHandler messageHandler;
	private final boolean isPublic;
	private final Integer ping;

	public GameController(
			@Value("${ghs-server.public:false}") boolean isPublic,
			@Value("${ghs-server.ping:}") Integer ping,
			Manager manager,
			AccessGuard accessGuard,
			Gson gson,
			MessageHandler messageHandler) {
		this.manager = manager;
		this.accessGuard = accessGuard;
		this.gson = gson;
		this.messageHandler = messageHandler;
		this.isPublic = isPublic;
		this.ping = ping;
	}

	protected long getGameId(String gameCode, boolean create, HttpServletRequest request) {
		if (!StringUtils.hasText(gameCode)) {
			throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
		} else if (gameCode.length() > 1024) {
			throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "game code too long");
		}

		String address = request.getRemoteAddr();
		if (accessGuard.blocked(address)) {
			throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS);
		}

		Long gameId = manager.getGameIdByGameCode(gameCode);

		if (gameId == null) {
			if (!accessGuard.attempt(address)) {
				throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS);
			}
			// if first game code or public create new game for game code, only on requesting the game
			if (create && (manager.countGameCodes() == 0 || isPublic)) {
				gameId = manager.createGameForCode(gameCode, new GameModel());
			} else {
				throw new ResponseStatusException(HttpStatus.FORBIDDEN);
			}
		}

		return gameId;
	}

	// read after the game code is checked, unauthorized requests never get buffered
	private static String body(HttpServletRequest request) {
		try {
			Charset charset = request.getCharacterEncoding() != null ? Charset.forName(request.getCharacterEncoding())
					: StandardCharsets.UTF_8;
			return StreamUtils.copyToString(request.getInputStream(), charset);
		} catch (IOException | IllegalArgumentException e) {
			throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "invalid payload");
		}
	}

	protected GameModel getGame(long gameId) {
		GameModel game = manager.getGame(gameId);

		if (game == null) {
			throw new ResponseStatusException(HttpStatus.NO_CONTENT);
		}

		game.setServerPing(ping);

		return game;
	}

	@GetMapping(produces = { MediaType.APPLICATION_JSON_VALUE })
	public String requestGame(@RequestHeader(name = HttpHeaders.AUTHORIZATION) String gameCode,
			HttpServletRequest request) {
		return gson.toJson(getGame(getGameId(gameCode, true, request)));
	}

	@PostMapping(produces = { MediaType.APPLICATION_JSON_VALUE })
	public String updateGame(@RequestHeader(name = HttpHeaders.AUTHORIZATION) String gameCode,
			@RequestParam Optional<Boolean> silent, HttpServletRequest request) {

		long gameId = getGameId(gameCode, false, request);

		Permissions permissions = manager.getPermissionsByGameCode(gameCode);

		String payload = body(request);

		synchronized (manager.gameLock(gameId)) {
			return updateGame(gameId, permissions, payload, silent.isPresent() && silent.get());
		}
	}

	private String updateGame(long gameId, Permissions permissions, String payload, boolean silent) {
		GameModel game = getGame(gameId);

		try {
			GameModel gameUpdate = null;
			JsonArray undoInfo = null;
			JsonObject data = JsonParser.parseString(payload).getAsJsonObject();

			if (data.has("game")) {
				gameUpdate = gson.fromJson(data.get("game"), GameModel.class);
				if (data.has("undoinfo")) {
					undoInfo = data.get("undoinfo").getAsJsonArray();
				}
			} else {
				gameUpdate = gson.fromJson(payload, GameModel.class);
			}

			if (gameUpdate == null) {
				throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "invalid game payload");
			}

			if (!Manager.validRevision(gameUpdate.getRevision())) {
				throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
						"invalid revision: " + gameUpdate.getRevision());
			} else if (Objects.equals(gameUpdate.getRevision(), game.getRevision())) {
				if (!manager.sameState(game, gameUpdate)) {
					throw new ResponseStatusException(HttpStatus.CONFLICT,
							"conflicting revision: " + gameUpdate.getRevision());
				}
				game.setPlaySeconds(gameUpdate.getPlaySeconds());
				gameUpdate = game;
			} else if (gameUpdate.getRevision() < game.getRevision()) {
				throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
						"invalid revision: " + gameUpdate.getRevision());
			} else {
				gameUpdate.setRevision(Manager.limitRevision(gameUpdate.getRevision(), game.getRevision()));
			}

			if (permissions != null) {
				String permissionError = PermissionChecks.check(permissions, game, gameUpdate, gson);
				if (permissionError != null) {
					throw new ResponseStatusException(HttpStatus.FORBIDDEN, permissionError);
				}
			}

			gameUpdate.setServer(false);
			manager.setGame(gameId, gameUpdate);

			if (!silent) {
				JsonObject additional = new JsonObject();
				if (undoInfo != null) {
					additional.add("undoinfo", undoInfo);
				}
				messageHandler.broadcastGame(gameId, null, "game", gameUpdate, additional);
			}

			gameUpdate.setServer(false);
			gameUpdate.setServerPing(ping);
			return gson.toJson(gameUpdate);
		} catch (GameTooLargeException e) {
			throw new ResponseStatusException(HttpStatus.CONTENT_TOO_LARGE, e.getMessage());
		} catch (Exception e) {
			if (!(e instanceof ResponseStatusException)) {
				throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "invalid game payload");
			} else {
				throw (ResponseStatusException) e;
			}
		}
	}

	private static JsonObject parseObject(String payload) {
		try {
			return JsonParser.parseString(payload).getAsJsonObject();
		} catch (RuntimeException e) {
			throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "invalid payload");
		}
	}

	@PostMapping(value = "/initiative", produces = { MediaType.APPLICATION_JSON_VALUE })
	public String setInitiative(@RequestHeader(name = HttpHeaders.AUTHORIZATION) String gameCode,
			HttpServletRequest request) {

		long gameId = getGameId(gameCode, false, request);

		Permissions permissions = manager.getPermissionsByGameCode(gameCode);

		JsonObject data = parseObject(body(request));

		if (!data.has("playerNumber") || !data.has("initiative")) {
			throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "invalid game payload");
		}

		synchronized (manager.gameLock(gameId)) {
			return setInitiative(gameId, permissions, data);
		}
	}

	private String setInitiative(long gameId, Permissions permissions, JsonObject data) {
		GameModel game = getGame(gameId);

		try {
			boolean changed = false;
			int playerNumber = data.get("playerNumber").getAsInt();
			int initiative = data.get("initiative").getAsInt();
			boolean longRest = initiative == 99 && data.has("longRest") && data.get("longRest").getAsBoolean();
			boolean force = data.has("force") && data.get("force").getAsBoolean();

			if (!force && game.getState().equals(GameState.NEXT)) {
				throw new ResponseStatusException(HttpStatus.FORBIDDEN,
						"Do not set Initiative after Draw!");
			}

			if (permissions != null) {
				if (!permissions.isCharacters()) {
					boolean characterPermission = false;
					for (GameCharacterModel character : game.getCharacters()) {
						if (character.getNumber() == playerNumber) {
							for (Identifier characterFigure : permissions.getCharacter()) {
								if (characterFigure.getName().equals(character.getName())
										&& characterFigure.getEdition().equals(character.getEdition())) {
									characterPermission = true;
									break;
								}
							}
						}
					}
					if (!characterPermission) {
						throw new ResponseStatusException(HttpStatus.FORBIDDEN,
								"Permission(s) missing: characters");
					}
				}
			}

			for (GameCharacterModel character : game.getCharacters()) {
				if (character.getNumber() == playerNumber
						&& (character.getInitiative() != initiative || character.isLongRest() != longRest)) {
					character.setInitiative(initiative);
					character.setLongRest(longRest);
					changed = true;
				}
			}

			if (!changed) {
				throw new ResponseStatusException(HttpStatus.NOT_MODIFIED);
			}

			game.setRevision(game.getRevision() + 1);
			game.setServer(false);
			manager.setGame(gameId, game);

			JsonArray undoInfo = new JsonArray();
			undoInfo.add("serverSync");
			undoInfo.add("setInitiative");
			undoInfo.add("#" + playerNumber);
			undoInfo.add(initiative);
			JsonObject additional = new JsonObject();
			additional.add("undoinfo", undoInfo);
			messageHandler.broadcastGame(gameId, null, "game", game, additional);

			game.setServer(false);
			game.setServerPing(ping);
			return gson.toJson(game);
		} catch (Exception e) {
			if (!(e instanceof ResponseStatusException)) {
				throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "invalid game payload");
			} else {
				throw (ResponseStatusException) e;
			}
		}
	}

	@PostMapping(value = "/command")
	public void remoteCommand(@RequestHeader(name = HttpHeaders.AUTHORIZATION) String gameCode,
			HttpServletRequest request) {

		long gameId;
		try {
			gameId = getGameId(gameCode, false, request);
		} catch (ResponseStatusException e) {
			if (e.getStatusCode() == HttpStatus.FORBIDDEN) {
				throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "invalid authorization");
			}
			throw e;
		}

		Permissions permissions = manager.getPermissionsByGameCode(gameCode);

		if (permissions != null) {
			throw new ResponseStatusException(HttpStatus.FORBIDDEN, "missing permissions");
		}

		JsonObject data = parseObject(body(request));

		if (!data.has("id")) {
			throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "invalid command payload");
		}

		JsonObject response = new JsonObject();
		response.addProperty("type", "remoteCommand");
		response.add("payload", data);
		messageHandler.broadcast(gameId, null, response);

	}
}

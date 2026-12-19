package de.champonthis.ghs.server.socket;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.LinkedList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;

import de.champonthis.ghs.server.businesslogic.AccessGuard;
import de.champonthis.ghs.server.businesslogic.JsonPatch;
import de.champonthis.ghs.server.businesslogic.JsonPatch.JsonPatchException;
import de.champonthis.ghs.server.businesslogic.Manager;
import de.champonthis.ghs.server.businesslogic.Manager.GameTooLargeException;
import de.champonthis.ghs.server.businesslogic.PermissionChecks;
import de.champonthis.ghs.server.entity.GameCode;
import de.champonthis.ghs.server.model.GameModel;
import de.champonthis.ghs.server.model.Identifier;
import de.champonthis.ghs.server.model.Party;
import de.champonthis.ghs.server.model.Permissions;
import de.champonthis.ghs.server.model.Settings;
import de.champonthis.ghs.server.socket.exception.SendErrorException;
import de.champonthis.ghs.server.socket.model.MessageType;
import de.champonthis.ghs.server.socket.model.WebSocketSessionContainer;

@Component
public class MessageHandler extends TextWebSocketHandler {

	// ordered by connection, the first session of a game is its server session
	private final List<WebSocketSessionContainer> webSocketSessions = new CopyOnWriteArrayList<>();

	private final Manager manager;
	private final AccessGuard accessGuard;
	private final Gson gson;

	private final String buildVersion;
	private final boolean isPublic;
	private final boolean debug;
	private final Integer ping;
	private final int maxGameCodes;
	private final int maxConnections;
	private final long joinTimeout;

	public MessageHandler(
			@Value("${build.version}") String buildVersion,
			@Value("${ghs-server.public:false}") boolean isPublic,
			@Value("${ghs-server.debug:false}") boolean debug,
			@Value("${ghs-server.ping:}") Integer ping,
			@Value("${ghs-server.maxGameCodes:20}") int maxGameCodes,
			@Value("${ghs-server.maxConnections:50}") int maxConnections,
			@Value("${ghs-server.joinTimeout:30}") int joinTimeout,
			Manager manager,
			AccessGuard accessGuard,
			Gson gson) {
		this.manager = manager;
		this.accessGuard = accessGuard;
		this.gson = gson;
		this.buildVersion = buildVersion;
		this.isPublic = isPublic;
		this.debug = debug;
		this.ping = ping;
		this.maxGameCodes = maxGameCodes;
		this.maxConnections = maxConnections;
		this.joinTimeout = joinTimeout * 1000L;
	}

	@Override
	public void afterConnectionEstablished(WebSocketSession session) throws Exception {
		super.afterConnectionEstablished(session);
		InetSocketAddress remote = session.getRemoteAddress();
		InetAddress inetAddress = remote != null ? remote.getAddress() : null;
		String address = AccessGuard.key(address(session));
		// reverse proxies and local networks connect many clients with one address
		boolean limited = maxConnections > 0 && inetAddress != null && !inetAddress.isLoopbackAddress()
				&& !inetAddress.isSiteLocalAddress() && !inetAddress.isLinkLocalAddress();
		if (limited && webSocketSessions.stream()
				.filter(container -> address.equals(container.getAddress())).count() >= maxConnections) {
			session.close(CloseStatus.POLICY_VIOLATION);
			return;
		}
		WebSocketSessionContainer container = new WebSocketSessionContainer(-1, session, address,
				Math.max(16 * 1024 * 1024, 2L * manager.getMaxMessageSize()));
		webSocketSessions.add(container);
		closeWithoutGame(container);
	}

	private void closeWithoutGame(WebSocketSessionContainer container) {
		accessGuard.schedule(() -> {
			if (container.getGameId() == -1 && container.getSession().isOpen()) {
				container.close(CloseStatus.POLICY_VIOLATION);
			}
		}, joinTimeout);
	}

	@Override
	public void afterConnectionClosed(WebSocketSession session, CloseStatus status) throws Exception {
		super.afterConnectionClosed(session, status);
		WebSocketSessionContainer closed = findContainer(session);
		if (closed == null) {
			return;
		}
		long gameId = closed.getGameId();
		boolean server = gameId != -1 && serverContainer(gameId) == closed;
		webSocketSessions.remove(closed);
		if (server) {
			try {
				// only the next session becomes the server session, all others keep their flag
				synchronized (manager.gameLock(gameId)) {
					WebSocketSessionContainer next = serverContainer(gameId);
					GameModel game = next != null ? manager.getGame(gameId) : null;
					if (game != null) {
						game.setServer(true);
						game.setServerPing(ping);
						JsonObject response = new JsonObject();
						response.addProperty("type", "game-update");
						response.add("payload", gson.toJsonTree(game));
						response.addProperty("serverVersion", buildVersion);
						send(next, gson.toJson(response));
					}
				}
			} catch (Exception e) {
				if (debug) {
					e.printStackTrace();
				}
			}
		}
	}

	@Override
	public void handleMessage(WebSocketSession session, WebSocketMessage<?> message) throws Exception {
		super.handleMessage(session, message);
		if (message instanceof TextMessage textMessage) {
			WebSocketSessionContainer container = findContainer(session);
			if (container == null || container.isRejected()) {
				return;
			}
			String payload = textMessage.getPayload();
			try {
				JsonObject messageObject = JsonParser.parseString(payload).getAsJsonObject();

				if (messageObject.get("code") == null || messageObject.get("code").isJsonNull()) {
					sendError(session, "'code' missing");
				}

				String gameCode = messageObject.get("code").getAsString();

				if (!StringUtils.hasText(gameCode)) {
					sendError(session, "empty 'game code'");
				} else if (gameCode.length() > 1024) {
					sendError(session, "game code too long!");
				}

				boolean joined = container != null && container.getGameCode() != null;
				if (joined && !container.getGameCode().equals(gameCode)) {
					sendError(session, "Game code changed, reconnect to use another game code");
				}

				MessageType type = messageType(session, messageObject);

				String address = address(session);
				if (!joined && accessGuard.blocked(address)) {
					reject(session, container, "Too many invalid game codes, try again later");
				}

				// looked up once per session, changed permission codes update their sessions
				Long gameId = joined && container.getGameId() != -1 ? container.getGameId() : null;
				Permissions permissions = gameId != null ? manager.getPermissions(container.getPermissions()) : null;
				if (gameId == null) {
					GameCode gameCodeEntity = manager.getGameCode(gameCode);
					gameId = gameCodeEntity != null ? gameCodeEntity.getGameId() : null;
					permissions = manager.getPermissions(gameCodeEntity);
				}

				if (gameId == null) {
					// if first game code or public create new game for game code, only clients joining a game create it
					if (!accessGuard.attempt(address)) {
						reject(session, container, "Too many invalid game codes, try again later");
					}
					if (type == MessageType.REQUEST_GAME && (manager.countGameCodes() == 0 || isPublic)) {
						GameModel game = new GameModel();
						if (messageObject.get("payload") != null && !messageObject.get("payload").isJsonNull()) {
							game = gson.fromJson(messageObject.get("payload"), GameModel.class);
						}
						if (game.getRevision() != null && !Manager.validRevision(game.getRevision())) {
							sendError(session, "invalid revision");
						}
						gameId = manager.createGameForCode(gameCode, game);
						// the code might have been created in the meantime
						permissions = manager.getPermissionsByGameCode(gameCode);
					} else {
						reject(session, container, "Invalid game code '" + gameCode + "'");
					}
				}

				synchronized (manager.gameLock(gameId)) {
					if (container != null && !joined) {
						// read again under the lock of permission updates, which update the sessions of the code
						permissions = manager.getPermissionsByGameCode(gameCode);
						container.setGameCode(gameCode);
						container.setPermissions(permissions != null ? gson.toJson(permissions) : null);
					}
					handleGameMessage(session, messageObject, type, gameCode, gameId, permissions);
				}
			} catch (Exception e) {
				if (!(e instanceof SendErrorException)) {
					// exception messages can contain internals (queries, paths, parts of the message)
					sendError(session, e instanceof GameTooLargeException ? e.getMessage()
							: e instanceof JsonParseException || e instanceof IllegalStateException
									|| e instanceof UnsupportedOperationException
									|| e instanceof IllegalArgumentException ? "invalid message" : "server error",
							false);
					if (debug) {
						e.printStackTrace();
					}
				}
			}
		}
	}

	private MessageType messageType(WebSocketSession session, JsonObject messageObject) throws Exception {
		if (messageObject.get("type") == null || messageObject.get("type").isJsonNull()) {
			sendError(session, "'type' missing");
		}
		try {
			return MessageType
					.valueOf(messageObject.get("type").getAsString().toUpperCase(Locale.ROOT).replace("-", "_"));
		} catch (IllegalArgumentException e) {
			sendError(session, "invalid message type");
			return null;
		}
	}

	private void handleGameMessage(WebSocketSession session, JsonObject messageObject, MessageType type,
			String gameCode, long gameId, Permissions permissions) throws Exception {
		boolean server = isServerSession(session, gameId);
		GameModel game = null;

		// ping and settings messages do not need the game
		if (type == MessageType.GAME || type == MessageType.GAME_UNDO || type == MessageType.GAME_REDO
				|| type == MessageType.GAME_UPDATE || type == MessageType.GAME_PATCH || type == MessageType.REQUEST_GAME) {
			game = manager.getGame(gameId);

			if (game == null) {
				sendError(session, "No game found for 'id=" + gameId + "'");
			}

			if (game.getParty() == null) {
				game.setParty(new Party());
			}

			game.setServer(server);
			game.setServerPing(ping);
		}

		switch (type) {
			case ERROR:
				sendError(session, "cannot send errors to server!");
				break;
			case PING:
				JsonObject pingMessage = new JsonObject();
				pingMessage.addProperty("type", "ping");
				pingMessage.addProperty("message", "pong");
				pingMessage.addProperty("serverVersion", buildVersion);
				send(session, new TextMessage(gson.toJson(pingMessage)));
				break;
			case GAME:
			case GAME_UNDO:
			case GAME_REDO:
				if (messageObject.get("payload") == null || messageObject.get("payload").isJsonNull()) {
					sendError(session, "'payload' missing");
				}

				GameModel gameUpdate = gson.fromJson(messageObject.get("payload"), GameModel.class);

				if (gameUpdate == null) {
					sendError(session, "invalid game payload");
				}

				boolean rejected = false;
				if (!Manager.validRevision(gameUpdate.getRevision())) {
					sendError(session, "invalid revision");
				} else if (Objects.equals(gameUpdate.getRevision(), game.getRevision())) {
					// same revision with another state: the update crossed another client's update
					rejected = !manager.sameState(game, gameUpdate);
					game.setPlaySeconds(gameUpdate.getPlaySeconds());
					gameUpdate = game;
				} else if (gameUpdate.getRevision() < game.getRevision()) {
					sendError(session, "invalid revision");
				} else {
					gameUpdate.setRevision(Manager.limitRevision(gameUpdate.getRevision(), game.getRevision()));
				}

				if (permissions != null) {
					String permissionError = PermissionChecks.check(permissions, game, gameUpdate, gson);
					if (permissionError != null) {
						sendError(session, permissionError);
					}
				}

				gameUpdate.setServer(false);
				gameUpdate.setServerPing(ping);
				manager.setGame(gameId, gameUpdate);

				JsonObject undoInfo = new JsonObject();
				undoInfo.add("undoinfo", messageObject.get("undoinfo"));
				undoInfo.add("revision", messageObject.get("revision"));
				undoInfo.add("undolength", messageObject.get("undolength"));
				broadcastGame(gameId, session, type.toString().toLowerCase(Locale.ROOT).replace('_', '-'), gameUpdate,
						undoInfo);

				if (rejected) {
					sendRejected(session, gameUpdate, server, null, null);
				}
				break;
			case GAME_PATCH:
				if (messageObject.get("payload") == null || !messageObject.get("payload").isJsonArray()) {
					sendError(session, "'payload' missing");
				}
				// an error instead of a rejection, the client would rebase and send the same patch again
				if (messageObject.get("payload").getAsJsonArray().size() > JsonPatch.MAX_OPERATIONS) {
					sendError(session, "too many patch operations");
				}

				String kind = messageObject.has("kind") && !messageObject.get("kind").isJsonNull()
						? messageObject.get("kind").getAsString()
						: "game";
				if (!List.of("game", "game-undo", "game-redo").contains(kind)) {
					sendError(session, "invalid kind");
				}
				JsonElement seq = messageObject.get("seq");

				GameModel patched;
				try {
					patched = gson.fromJson(
							JsonPatch.applyInPlace(gson.toJsonTree(game), messageObject.get("payload").getAsJsonArray()),
							GameModel.class);
				} catch (JsonPatchException | JsonParseException e) {
					sendRejected(session, game, server, seq, "conflict");
					break;
				}

				long revision = game.getRevision() + 1;
				JsonElement gameRevision = messageObject.get("gameRevision");
				if (gameRevision != null && gameRevision.isJsonPrimitive()
						&& gameRevision.getAsJsonPrimitive().isNumber()) {
					revision = Math.max(revision, Manager.limitRevision(gameRevision.getAsLong(), game.getRevision()));
				}
				if (!Manager.validRevision(revision)) {
					sendError(session, "invalid revision");
				}
				patched.setRevision(revision);
				JsonElement revisionOffset = messageObject.get("revisionOffset");
				if (revisionOffset != null && revisionOffset.isJsonPrimitive()
						&& revisionOffset.getAsJsonPrimitive().isNumber()) {
					patched.setRevisionOffset(revisionOffset.getAsInt());
				}
				JsonElement playSeconds = messageObject.get("playSeconds");
				if (playSeconds != null && playSeconds.isJsonPrimitive()
						&& playSeconds.getAsJsonPrimitive().isNumber()) {
					patched.setPlaySeconds(playSeconds.getAsLong());
				}

				if (permissions != null) {
					String permissionError = PermissionChecks.check(permissions, game, patched, gson);
					if (permissionError != null) {
						// the checks adjust the given game, the rejection carries the stored one
						GameModel stored = manager.getGame(gameId);
						stored.setServerPing(ping);
						sendRejected(session, stored, server, seq, "permission");
						sendError(session, permissionError);
					}
				}

				patched.setServer(false);
				patched.setServerPing(ping);
				manager.setGame(gameId, patched);

				JsonObject patchUndoInfo = new JsonObject();
				patchUndoInfo.add("undoinfo", messageObject.get("undoinfo"));
				patchUndoInfo.add("revision", messageObject.get("revision"));
				patchUndoInfo.add("undolength", messageObject.get("undolength"));
				broadcastGame(gameId, session, kind, patched, patchUndoInfo);

				JsonObject ack = new JsonObject();
				ack.addProperty("type", "game-patch-ack");
				ack.add("seq", seq);
				ack.addProperty("revision", revision);
				ack.addProperty("serverVersion", buildVersion);
				send(session, new TextMessage(gson.toJson(ack)));
				break;
			case GAME_UPDATE:
				if (messageObject.get("payload") == null || messageObject.get("payload").isJsonNull()) {
					sendError(session, "'payload' missing");
				}

				GameModel updateGame = gson.fromJson(messageObject.get("payload"), GameModel.class);

				if (updateGame == null) {
					sendError(session, "invalid game payload");
				}

				game.setPlaySeconds(updateGame.getPlaySeconds());
				game.setServer(false);
				manager.setGame(gameId, game);

				// clients only take revision and play time from game updates
				GameModel update = new GameModel();
				update.setRevision(game.getRevision());
				update.setPlaySeconds(game.getPlaySeconds());
				broadcastGame(gameId, session, "game-update", update, null);
				break;
			case PERMISSIONS:
				if (permissions != null) {
					sendError(session, "Cannot create permissions!");
				}

				if (messageObject.get("payload") == null || messageObject.get("payload").isJsonNull()) {
					sendError(session, "'payload' missing");
				}

				JsonElement payload = messageObject.get("payload");
				if (!payload.isJsonObject() || !payload.getAsJsonObject().has("code")
						|| !payload.getAsJsonObject().has("permissions")) {
					sendError(session, "invalid 'payload'");
				}

				String permissionGameCode = payload.getAsJsonObject().get("code").getAsString();

				if (!StringUtils.hasText(permissionGameCode)) {
					sendError(session, "empty 'game code'");
				} else if (permissionGameCode.length() > 1024) {
					sendError(session, "game code too long!");
				}

				Long permissionGameId = manager.getGameIdByGameCode(permissionGameCode);

				// the answer tells that a code of another game exists, limited like guessing codes
				if (permissionGameId != null && !permissionGameId.equals(gameId)
						&& !accessGuard.attempt(address(session))) {
					reject(session, findContainer(session), "Too many invalid game codes, try again later");
				}
				if (permissionGameId != null && !permissionGameId.equals(gameId)
						|| permissionGameCode.equals(gameCode)) {
					sendError(session, "'game code' already in use");
				}
				if (permissionGameId == null && manager.countGameCodes(gameId) >= maxGameCodes) {
					sendError(session, "too many game codes");
				}

				if (permissionGameId != null
						&& manager.getPermissionsByGameCode(permissionGameCode) == null) {
					sendError(session, "cannot overwrite root permissions");
				}

				Permissions permissionPermissions = gson.fromJson(
						payload.getAsJsonObject().get("permissions"),
						Permissions.class);

				if (permissionPermissions.isCharacters()) {
					permissionPermissions.setCharacter(new LinkedList<Identifier>());
				}

				if (permissionPermissions.isMonsters()) {
					permissionPermissions.setMonster(new LinkedList<Identifier>());
				}

				String permissionsJson = gson.toJson(permissionPermissions);
				manager.saveGameCode(permissionGameCode, permissionsJson, gameId);
				webSocketSessions.stream().filter(container -> permissionGameCode.equals(container.getGameCode()))
						.forEach(container -> container.setPermissions(permissionsJson));
				break;
			case REQUEST_GAME:
				JsonObject gameResponse = new JsonObject();
				gameResponse.addProperty("type", "game");
				gameResponse.add("payload", gson.toJsonTree(game));
				JsonArray capabilities = new JsonArray();
				capabilities.add("game-patch");
				gameResponse.add("capabilities", capabilities);
				gameResponse.addProperty("serverVersion", buildVersion);
				send(session, new TextMessage(gson.toJson(gameResponse)));

				JsonObject permissionsResponse = new JsonObject();
				permissionsResponse.addProperty("type", "permissions");
				permissionsResponse.add("payload", gson.toJsonTree(permissions));
				permissionsResponse.addProperty("serverVersion", buildVersion);
				send(session, new TextMessage(gson.toJson(permissionsResponse)));

				// ask the server session for its current state (play time)
				if (!game.isServer()) {
					WebSocketSessionContainer serverContainer = serverContainer(gameId);
					if (serverContainer != null) {
						JsonObject updateResponse = new JsonObject();
						updateResponse.addProperty("type", "requestUpdate");
						updateResponse.addProperty("serverVersion", buildVersion);
						send(serverContainer, updateResponse);
					}
				}

				break;
			case REQUEST_SETTINGS:
				Settings settings = manager.getSettings(gameId);
				JsonObject settingsRequestResponse = new JsonObject();
				settingsRequestResponse.addProperty("type", "settings");

				if (settings != null) {
					settingsRequestResponse.add("payload", gson.toJsonTree(settings));
				}
				settingsRequestResponse.addProperty("serverVersion", buildVersion);
				send(session, new TextMessage(gson.toJson(settingsRequestResponse)));
				break;
			case SETTINGS:
				// not "Permission(s) missing", clients undo their last game change on that error
				if (permissions != null && !permissions.isSettings()) {
					sendError(session, "Settings permission missing");
				}

				if (messageObject.get("payload") == null || messageObject.get("payload").isJsonNull()) {
					sendError(session, "'payload' missing");
				}

				Settings settingsUpdate = gson.fromJson(messageObject.get("payload"), Settings.class);

				if (settingsUpdate == null) {
					sendError(session, "invalid settings payload");
				}

				if (manager.getSettings(gameId) == null) {
					manager.createSettings(settingsUpdate, gameId);
				} else {
					manager.setSettings(settingsUpdate, gameId);
				}

				JsonObject settingsResponse = new JsonObject();
				settingsResponse.addProperty("type", "settings");
				settingsResponse.add("payload", gson.toJsonTree(settingsUpdate));
				broadcast(gameId, session, settingsResponse);
				break;
			default:
				sendError(session, "invalid message type");
				break;
		}
	}

	/**
	 * Sends the game to all sessions of the game except {@code exclude}, each with
	 * its own server flag.
	 */
	public void broadcastGame(long gameId, WebSocketSession exclude, String type, GameModel game,
			JsonObject additional) {
		WebSocketSessionContainer serverContainer = serverContainer(gameId);
		game.setServer(false);
		game.setServerPing(ping);
		// serialized once, only the server flag differs per session
		JsonObject payload = gson.toJsonTree(game).getAsJsonObject();
		JsonObject response = new JsonObject();
		response.addProperty("type", type);
		response.add("payload", payload);
		if (additional != null) {
			additional.entrySet().forEach(entry -> response.add(entry.getKey(), entry.getValue()));
		}
		response.addProperty("serverVersion", buildVersion);
		// serialized at most twice, with and without server flag
		payload.addProperty("server", false);
		String message = gson.toJson(response);
		String serverMessage = null;
		for (WebSocketSessionContainer container : webSocketSessions) {
			if (container.getGameId() != gameId || container.isSession(exclude)) {
				continue;
			}
			if (container == serverContainer) {
				if (serverMessage == null) {
					payload.addProperty("server", true);
					serverMessage = gson.toJson(response);
				}
				send(container, serverMessage);
			} else {
				send(container, message);
			}
		}
	}

	/**
	 * Sends the message to all sessions of the game except {@code exclude}.
	 */
	public void broadcast(long gameId, WebSocketSession exclude, JsonObject message) {
		message.addProperty("serverVersion", buildVersion);
		for (WebSocketSessionContainer container : webSocketSessions) {
			if (container.getGameId() == gameId && !container.isSession(exclude)) {
				send(container, message);
			}
		}
	}

	private void send(WebSocketSessionContainer container, JsonObject message) {
		send(container, gson.toJson(message));
	}

	private void send(WebSocketSessionContainer container, String message) {
		container.send(new TextMessage(message));
	}

	private void send(WebSocketSession session, TextMessage message) throws IOException {
		WebSocketSessionContainer container = findContainer(session);
		if (container != null) {
			container.send(message);
		} else {
			session.sendMessage(message);
		}
	}

	private WebSocketSessionContainer findContainer(WebSocketSession session) {
		for (WebSocketSessionContainer container : webSocketSessions) {
			if (container.isSession(session)) {
				return container;
			}
		}
		return null;
	}

	// the first session of a game is its server session
	private WebSocketSessionContainer serverContainer(long gameId) {
		for (WebSocketSessionContainer container : webSocketSessions) {
			if (container.getGameId() == gameId) {
				return container;
			}
		}
		return null;
	}

	/**
	 * Assigns the session to the game and returns whether it is the first
	 * (server) session of the game.
	 */
	public boolean isServerSession(WebSocketSession session, long gameId) {
		boolean earlierSession = false;
		for (WebSocketSessionContainer container : webSocketSessions) {
			if (container.isSession(session)) {
				container.setGameId(gameId);
				return !earlierSession;
			} else if (container.getGameId() == gameId) {
				earlierSession = true;
			}
		}
		return false;
	}

	private static String address(WebSocketSession session) {
		InetSocketAddress address = session.getRemoteAddress();
		return address != null && address.getAddress() != null ? address.getAddress().getHostAddress() : "unknown";
	}

	/**
	 * Rejects the session delayed and ignores its further messages, the delay
	 * slows down guessing game codes without blocking a thread.
	 */
	private void reject(WebSocketSession session, WebSocketSessionContainer container, String message)
			throws SendErrorException {
		if (container != null) {
			container.setRejected(true);
		}
		accessGuard.delayed(() -> {
			try {
				sendError(session, message, false);
				if (container != null) {
					container.close(CloseStatus.POLICY_VIOLATION);
				} else {
					session.close(CloseStatus.POLICY_VIOLATION);
				}
			} catch (Exception e) {
				if (debug) {
					e.printStackTrace();
				}
			}
		});
		throw new SendErrorException("Error: " + message);
	}

	// the current game for a sender whose update was not applied
	private void sendRejected(WebSocketSession session, GameModel game, boolean server, JsonElement seq,
			String reason) throws IOException {
		JsonObject payload = gson.toJsonTree(game).getAsJsonObject();
		payload.addProperty("server", server);
		JsonObject response = new JsonObject();
		response.addProperty("type", "game");
		response.add("payload", payload);
		response.addProperty("rejected", true);
		if (seq != null) {
			response.add("seq", seq);
		}
		if (reason != null) {
			response.addProperty("reason", reason);
		}
		response.addProperty("serverVersion", buildVersion);
		send(session, new TextMessage(gson.toJson(response)));
	}

	protected void sendError(WebSocketSession session, String message) throws Exception {
		sendError(session, message, true);
	}

	protected void sendError(WebSocketSession session, String message, boolean stop) throws Exception {
		JsonObject error = new JsonObject();
		error.addProperty("type", "error");
		error.addProperty("message", message);
		error.addProperty("serverVersion", buildVersion);
		send(session, new TextMessage(gson.toJson(error)));
		if (stop) {
			throw new SendErrorException("Error: " + message);
		}
	}

}

package smphone.relay;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import org.java_websocket.WebSocket;
import org.java_websocket.drafts.Draft_6455;
import org.java_websocket.handshake.ClientHandshake;
import org.java_websocket.protocols.Protocol;
import org.java_websocket.server.WebSocketServer;

/**
 * Connects phones to each other. Control messages are JSON text frames; call audio and video are binary
 * frames ([1 = audio | 2 = video] + payload) that are only ever forwarded to the person you are in a call with.
 *
 * Every state change happens while holding this object's lock.
 */
public final class Relay extends WebSocketServer {
	static final int MAX_FRAME = 700_000;
	static final int MAX_TEXT = 1_000;
	static final int MAX_PHOTO = 600_000;
	/** A FaceTime video message: a few seconds of small pictures and sound. */
	static final int MAX_CLIP = 650_000;
	static final int MAX_AUDIO_FRAME = 2_000;
	static final int MAX_VIDEO_FRAME = 60_000;
	static final int RING_SECONDS = 30;

	private static final Gson GSON = new Gson();

	private final boolean dev;
	/** Lets the built-in TestFriend in without a Minecraft account. Made fresh each start and never leaves the relay. */
	final String botSecret = UUID.randomUUID().toString();
	private volatile String botUuid;
	private boolean testFriend;
	private final Store store;
	private final Map<String, Session> online = new HashMap<>();
	private final SecureRandom random = new SecureRandom();
	private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
	private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> {
		Thread t = new Thread(r, "relay-timer");
		t.setDaemon(true);
		return t;
	});

	/** One connected phone. */
	private static final class Session {
		final WebSocket socket;
		String nonce;
		String claimedName;
		boolean authStarted;
		String uuid;
		Call call;
		double controlBudget = 40;
		double mediaBudget = 600_000;
		long lastRefill = System.nanoTime();

		Session(WebSocket socket) {
			this.socket = socket;
		}

		void refill() {
			long now = System.nanoTime();
			double seconds = (now - lastRefill) / 1e9;
			lastRefill = now;
			controlBudget = Math.min(40, controlBudget + seconds * 10);
			mediaBudget = Math.min(600_000, mediaBudget + seconds * 400_000);
		}
	}

	private static final class Call {
		final String id = UUID.randomUUID().toString();
		final Session caller;
		final Session callee;
		boolean video;
		boolean connected;
		ScheduledFuture<?> timeout;

		Call(Session caller, Session callee, boolean video) {
			this.caller = caller;
			this.callee = callee;
			this.video = video;
		}

		Session other(Session s) {
			return s == caller ? callee : caller;
		}
	}

	public Relay(InetSocketAddress address, Path dataFile, boolean dev) {
		super(address, 2, List.of(new Draft_6455(List.of(), List.of(new Protocol("")), MAX_FRAME)));
		this.dev = dev;
		this.store = new Store(dataFile);
		setReuseAddr(true);
		setTcpNoDelay(true);
		setConnectionLostTimeout(30);
		timer.scheduleWithFixedDelay(this::saveQuietly, 5, 5, TimeUnit.SECONDS);
	}

	public static void main(String[] args) throws Exception {
		int port = Integer.parseInt(System.getenv().getOrDefault("PORT", "8765"));
		String data = "relay-data/users.json";
		boolean dev = false;
		boolean testFriend = false;
		for (int i = 0; i < args.length; i++) {
			switch (args[i]) {
				case "--port" -> port = Integer.parseInt(args[++i]);
				case "--data" -> data = args[++i];
				case "--dev" -> dev = true;
				case "--test-friend" -> testFriend = true;
				default -> throw new IllegalArgumentException("Unknown option: " + args[i]);
			}
		}

		// Dev mode trusts whatever name a phone claims, so it must never be reachable from other machines.
		InetSocketAddress address = dev ? new InetSocketAddress("127.0.0.1", port) : new InetSocketAddress(port);
		Relay relay = new Relay(address, Path.of(data), dev);
		relay.testFriend = testFriend;
		Runtime.getRuntime().addShutdownHook(new Thread(relay::saveQuietly));
		relay.start();
	}

	@Override
	public void onStart() {
		System.out.println("SMPhone relay listening on port " + getPort() + (dev ? " (DEV MODE: this PC only, logins not checked)" : ""));
		if (testFriend) {
			TestFriend.startBuiltIn(getPort(), botSecret);
		}

		// A free Render server sleeps after 15 minutes with no visitors, and the next player then waits a minute for it to
		// wake. Visiting our own public address every 10 minutes keeps it awake (Render sets this address for us).
		String publicUrl = System.getenv("RENDER_EXTERNAL_URL");
		if (publicUrl != null && !publicUrl.isBlank()) {
			HttpRequest visit = HttpRequest.newBuilder(URI.create(publicUrl)).timeout(Duration.ofSeconds(30)).build();
			// The answer doesn't matter (a plain visit isn't a phone, so it is turned away); arriving is what counts.
			timer.scheduleWithFixedDelay(() -> http.sendAsync(visit, HttpResponse.BodyHandlers.discarding()), 10, 10, TimeUnit.MINUTES);
			System.out.println("Keeping awake by visiting " + publicUrl + " every 10 minutes");
		}
	}

	@Override
	public void onOpen(WebSocket socket, ClientHandshake handshake) {
		Session session = new Session(socket);
		byte[] nonce = new byte[20];
		random.nextBytes(nonce);
		session.nonce = HexFormat.of().formatHex(nonce);
		socket.setAttachment(session);
		JsonObject hello = packet("challenge");
		hello.addProperty("nonce", session.nonce);
		hello.addProperty("dev", dev);
		send(session, hello);
		timer.schedule(() -> {
			synchronized (this) {
				if (session.uuid == null) {
					kick(socket, 4001, "Login timed out");
				}
			}
		}, 20, TimeUnit.SECONDS);
	}

	@Override
	public void onClose(WebSocket socket, int code, String reason, boolean remote) {
		Session session = socket.getAttachment();
		if (session == null) {
			return;
		}

		synchronized (this) {
			if (session.call != null) {
				endCall(session.call, "disconnected");
			}

			if (session.uuid != null && online.get(session.uuid) == session) {
				online.remove(session.uuid);
				tellFriendsAboutPresence(session.uuid);
			}
		}
	}

	@Override
	public void onError(WebSocket socket, Exception e) {
		System.err.println("Relay error: " + e);
		if (socket == null) {
			// The server itself could not start, for example because the port is taken.
			System.exit(1);
		}
	}

	@Override
	public void onMessage(WebSocket socket, ByteBuffer data) {
		Session session = socket.getAttachment();
		int size = data.remaining();
		if (size < 2) {
			return;
		}

		synchronized (this) {
			Call call = session.call;
			if (session.uuid == null || call == null || !call.connected) {
				return;
			}

			byte kind = data.get(data.position());
			boolean video = kind == 2;
			if (kind != 1 && kind != 3 && !video || size > (video ? MAX_VIDEO_FRAME : MAX_AUDIO_FRAME)) {
				return;
			}

			session.refill();
			if (session.mediaBudget < size) {
				return;
			}

			session.mediaBudget -= size;
			WebSocket target = call.other(session).socket;
			// When the other side can't keep up, drop pictures so the voice stays live.
			if (target.isOpen() && !(video && target.hasBufferedData())) {
				target.send(data);
			}
		}
	}

	@Override
	public void onMessage(WebSocket socket, String text) {
		Session session = socket.getAttachment();
		try {
			JsonObject in = JsonParser.parseString(text).getAsJsonObject();
			String type = string(in, "t");
			synchronized (this) {
				session.refill();
				if (session.controlBudget < 1) {
					error(session, "Slow down a little");
					return;
				}

				session.controlBudget--;
				if (session.uuid == null) {
					if (type.equals("auth")) {
						startAuth(session, in);
					}

					return;
				}

				switch (type) {
					case "restore" -> restore(session, in.getAsJsonArray("friends"));
					case "friend_add" -> addFriend(session, string(in, "name"));
					case "code_setup" -> setUpCode(session, string(in, "salt"), in.has("codeOnly") && in.get("codeOnly").getAsBoolean());
					case "friend_accept" -> acceptFriend(session, string(in, "uuid"));
					case "friend_remove" -> removeFriend(session, string(in, "uuid"));
					case "msg" -> message(session, in);
					case "call" -> startCall(session, string(in, "to"), in.has("video") && in.get("video").getAsBoolean());
					case "call_accept" -> acceptCall(session);
					case "call_video" -> turnOnVideo(session);
					case "call_end" -> {
						if (session.call != null) {
							endCall(session.call, session.call.connected ? "ended" : session == session.call.callee ? "declined" : "cancelled");
						}
					}
					default -> {
					}
				}
			}
		} catch (RuntimeException e) {
			error(session, "Bad request");
		}
	}

	// ---- login ----

	/** The same calculation as the mod. Hashing means a relay can never pick an id that logs it in somewhere else. */
	static String serverId(String nonce) {
		try {
			byte[] hash = MessageDigest.getInstance("SHA-1").digest(("smphone-login:" + nonce).getBytes(StandardCharsets.UTF_8));
			return new BigInteger(hash).toString(16);
		} catch (Exception e) {
			throw new IllegalStateException(e);
		}
	}

	private void startAuth(Session session, JsonObject in) {
		String name = string(in, "name");
		if (session.authStarted || !name.matches("[A-Za-z0-9_]{1,16}")) {
			return;
		}

		session.authStarted = true;
		session.claimedName = name;
		if (in.has("bot") && botSecret.equals(string(in, "bot")) && session.socket.getRemoteSocketAddress().getAddress().isLoopbackAddress()) {
			botUuid = UUID.nameUUIDFromBytes(("SMPhoneBot:" + name).getBytes(StandardCharsets.UTF_8)).toString();
			finishAuth(session, botUuid, name);
			return;
		}

		if (dev) {
			UUID fake = UUID.nameUUIDFromBytes(("OfflinePlayer:" + name).getBytes(StandardCharsets.UTF_8));
			finishAuth(session, fake.toString(), name);
			return;
		}

		URI uri = URI.create("https://sessionserver.mojang.com/session/minecraft/hasJoined?username="
			+ URLEncoder.encode(name, StandardCharsets.UTF_8) + "&serverId=" + serverId(session.nonce));
		HttpRequest request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(12)).build();
		http.sendAsync(request, HttpResponse.BodyHandlers.ofString()).whenComplete((response, failure) -> {
			if (failure != null || response.statusCode() != 200 || response.body().isBlank()) {
				System.out.println("Login refused for " + name + ": " + (failure != null ? failure : "Mojang answered " + response.statusCode()));
				kick(session.socket, 4003, "Minecraft could not confirm this account");
				return;
			}

			try {
				JsonObject profile = JsonParser.parseString(response.body()).getAsJsonObject();
				String uuid = string(profile, "id").replaceFirst("(.{8})(.{4})(.{4})(.{4})(.{12})", "$1-$2-$3-$4-$5");
				synchronized (this) {
					finishAuth(session, uuid, string(profile, "name"));
				}
			} catch (RuntimeException e) {
				kick(session.socket, 4003, "Minecraft could not confirm this account");
			}
		});
	}

	/**
	 * Closes a connection with a reason. The reason is also sent as a message first, because some hosts (Render among
	 * them) lose the reason in the closing handshake.
	 */
	private static void kick(org.java_websocket.WebSocket socket, int code, String reason) {
		JsonObject bye = new JsonObject();
		bye.addProperty("t", "bye");
		bye.addProperty("code", code);
		bye.addProperty("reason", reason);
		if (socket.isOpen()) {
			socket.send(bye.toString());
		}

		socket.close(code, reason);
	}

	private void finishAuth(Session session, String uuid, String name) {
		if (!session.socket.isOpen()) {
			return;
		}

		session.uuid = uuid;
		if (!dev) {
			System.out.println("Signed in: " + name);
		}
		Session old = online.put(uuid, session);
		if (old != null) {
			if (old.call != null) {
				endCall(old.call, "disconnected");
			}

			kick(old.socket, 4002, "Signed in from another game");
		}

		Store.User user = store.login(uuid, name);
		JsonObject ready = packet("ready");
		ready.addProperty("uuid", uuid);
		ready.addProperty("name", name);
		send(session, ready);
		sendContacts(uuid);
		tellFriendsAboutPresence(uuid);
		for (JsonObject waiting : user.queue) {
			send(session, waiting);
			Session sender = online.get(waiting.get("from").getAsString());
			if (sender != null) {
				JsonObject ack = packet("msg_ack");
				ack.addProperty("id", waiting.get("id").getAsString());
				ack.addProperty("delivered", true);
				send(sender, ack);
			}
		}

		user.queue.clear();
		store.changed();
	}

	// ---- friends ----

	/**
	 * Free hosts can wipe the relay's files, so every phone keeps its own friend list and sends it after logging in.
	 * A friendship comes back only when both people list each other, so nobody can add themselves to a stranger.
	 */
	private void restore(Session session, JsonArray friends) {
		Store.User me = store.get(session.uuid);
		me.claims.clear();
		for (int i = 0; i < Math.min(friends.size(), 300); i++) {
			me.claims.add(friends.get(i).getAsString());
		}

		for (String uuid : me.claims) {
			Store.User other = store.get(uuid);
			if (other != null && !me.friends.contains(uuid) && (other.claims.contains(me.uuid) || other.friends.contains(me.uuid) || uuid.equals(botUuid))) {
				me.friends.add(uuid);
				other.friends.add(me.uuid);
				me.requests.remove(uuid);
				other.requests.remove(me.uuid);
				sendContacts(uuid);
			}
		}

		store.changed();
		sendContacts(me.uuid, true);
	}

	/** Letters and digits that can't be mixed up with each other (no 0/O or 1/I). */
	private static final String CODE_LETTERS = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";

	/**
	 * Friend codes. A code comes from the player's id and a secret their phone keeps, so it stays the same even if a
	 * free host wipes the relay's files, and the phone can make a new one if it leaks.
	 */
	private void setUpCode(Session session, String salt, boolean codeOnly) {
		if (salt.length() < 16 || salt.length() > 64) {
			return;
		}

		String code = makeCode(session.uuid, salt);
		store.setCode(store.get(session.uuid), code, codeOnly);
		JsonObject mine = packet("my_code");
		mine.addProperty("code", code);
		send(session, mine);
	}

	static String makeCode(String uuid, String salt) {
		try {
			byte[] hash = MessageDigest.getInstance("SHA-256").digest((uuid + ":" + salt).getBytes(StandardCharsets.UTF_8));
			StringBuilder code = new StringBuilder();
			for (int i = 0; i < 8; i++) {
				code.append(i == 4 ? "-" : "").append(CODE_LETTERS.charAt(hash[i] & 31));
			}

			return code.toString();
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}
	}

	/** Turns what someone typed into a code like K7QF-2XMD, or null if it can't be one. */
	static String asCode(String typed) {
		String letters = typed.toUpperCase(Locale.ROOT).replaceAll("[\\s-]", "");
		if (letters.length() != 8 || !letters.chars().allMatch(c -> CODE_LETTERS.indexOf(c) >= 0)) {
			return null;
		}

		return letters.substring(0, 4) + "-" + letters.substring(4);
	}

	/** Adds a friend by username, or by friend code. */
	private void addFriend(Session session, String typed) {
		String name = typed.strip();
		String code = asCode(name);
		boolean looksLikeCode = code != null && (name.contains("-") || store.byName(name) == null);
		Store.User target = looksLikeCode ? store.byCode(code) : store.byName(name);
		Store.User me = store.get(session.uuid);
		if (target == null) {
			error(session, looksLikeCode ? "No one has that code. Check it and try again" : name + " isn't on SMPhone yet. They need to open the game with it once");
		} else if (!looksLikeCode && target.codeOnly && target != me && !me.requests.contains(target.uuid)) {
			error(session, target.name + " only adds friends by code. Ask them for theirs");
		} else if (target == me) {
			error(session, "That's you!");
		} else if (me.friends.contains(target.uuid)) {
			error(session, "You're already friends with " + target.name);
		} else if (me.requests.contains(target.uuid)) {
			acceptFriend(session, target.uuid);
		} else {
			if (target.requests.size() < 100 && target.requests.add(me.uuid)) {
				store.changed();
				sendContacts(target.uuid);
			}

			info(session, "Friend request sent to " + target.name);
		}
	}

	private void acceptFriend(Session session, String uuid) {
		Store.User me = store.get(session.uuid);
		Store.User other = store.get(uuid);
		if (other == null || !me.requests.remove(uuid)) {
			return;
		}

		other.requests.remove(me.uuid);
		me.friends.add(uuid);
		other.friends.add(me.uuid);
		store.changed();
		sendContacts(me.uuid);
		sendContacts(uuid);
	}

	/** Removes a friend, or declines their request. */
	private void removeFriend(Session session, String uuid) {
		Store.User me = store.get(session.uuid);
		Store.User other = store.get(uuid);
		me.requests.remove(uuid);
		me.claims.remove(uuid);
		if (other != null) {
			other.claims.remove(me.uuid);
		}

		if (me.friends.remove(uuid) && other != null) {
			other.friends.remove(me.uuid);
			if (session.call != null && session.call.other(session).uuid.equals(uuid)) {
				endCall(session.call, "ended");
			}

			sendContacts(uuid);
		}

		store.changed();
		sendContacts(me.uuid);
	}

	private void sendContacts(String uuid) {
		sendContacts(uuid, false);
	}

	/** @param restored whether this answers the phone's own friend list, after which the phone trusts it fully */
	private void sendContacts(String uuid, boolean restored) {
		Session session = online.get(uuid);
		Store.User user = store.get(uuid);
		if (session == null || user == null) {
			return;
		}

		JsonObject out = packet("contacts");
		out.addProperty("restored", restored);
		out.add("friends", people(user.friends));
		out.add("requests", people(user.requests));
		send(session, out);
	}

	private JsonArray people(Iterable<String> uuids) {
		JsonArray list = new JsonArray();
		for (String uuid : uuids) {
			Store.User user = store.get(uuid);
			if (user != null) {
				JsonObject person = new JsonObject();
				person.addProperty("uuid", uuid);
				person.addProperty("name", user.name);
				person.addProperty("online", online.containsKey(uuid));
				list.add(person);
			}
		}

		return list;
	}

	private void tellFriendsAboutPresence(String uuid) {
		for (String friend : store.get(uuid).friends) {
			sendContacts(friend);
		}
	}

	// ---- messages ----

	private void message(Session session, JsonObject in) {
		String to = string(in, "to");
		String id = string(in, "id");
		String kind = string(in, "kind");
		String body = string(in, "body");
		Store.User me = store.get(session.uuid);
		if (!me.friends.contains(to)) {
			JsonObject fail = packet("msg_fail");
			fail.addProperty("id", id);
			send(session, fail);
			return;
		}

		boolean clip = kind.equals("clip");
		boolean photo = kind.equals("photo") || clip; // both are big, so both count towards the inbox's photo limit
		int max = clip ? MAX_CLIP : photo ? MAX_PHOTO : MAX_TEXT;
		if (!photo && !kind.equals("text") && !kind.equals("game") || id.length() > 64 || body.isEmpty() || body.length() > max) {
			error(session, "That message is too big to send");
			return;
		}

		JsonObject out = packet("msg");
		out.addProperty("from", session.uuid);
		out.addProperty("name", me.name);
		out.addProperty("id", id);
		out.addProperty("kind", kind);
		out.addProperty("body", body);
		out.addProperty("time", System.currentTimeMillis());

		Session target = online.get(to);
		boolean delivered = target != null && send(target, out);
		if (!delivered && !store.enqueue(to, out, photo)) {
			error(session, "Their inbox is full until they come online");
			return;
		}

		JsonObject ack = packet("msg_ack");
		ack.addProperty("id", id);
		ack.addProperty("delivered", delivered);
		send(session, ack);
	}

	// ---- calls ----

	private void startCall(Session session, String to, boolean video) {
		Session target = online.get(to);
		Store.User me = store.get(session.uuid);
		if (!me.friends.contains(to) || session.call != null) {
			return;
		}

		if (target == null || target.call != null) {
			JsonObject ended = packet("call_ended");
			ended.addProperty("reason", target == null ? "offline" : "busy");
			send(session, ended);
			return;
		}

		Call call = new Call(session, target, video);
		session.call = call;
		target.call = call;
		JsonObject ring = packet("ring");
		ring.addProperty("from", session.uuid);
		ring.addProperty("name", me.name);
		ring.addProperty("video", video);
		send(target, ring);
		call.timeout = timer.schedule(() -> {
			synchronized (this) {
				if (!call.connected) {
					endCall(call, "no_answer");
				}
			}
		}, RING_SECONDS, TimeUnit.SECONDS);
	}

	private void acceptCall(Session session) {
		Call call = session.call;
		if (call == null || call.callee != session || call.connected) {
			return;
		}

		call.connected = true;
		call.timeout.cancel(false);
		JsonObject started = packet("call_started");
		started.addProperty("video", call.video);
		send(call.caller, started);
		send(call.callee, started);
	}

	/** Either person can turn a voice call into a video call, without hanging up. */
	private void turnOnVideo(Session session) {
		Call call = session.call;
		if (call == null || !call.connected || call.video) {
			return;
		}

		call.video = true;
		JsonObject on = packet("call_video");
		on.addProperty("by", session.uuid);
		send(call.caller, on);
		send(call.callee, on);
	}

	private void endCall(Call call, String reason) {
		if (call.caller.call != call) {
			return;
		}

		call.caller.call = null;
		call.callee.call = null;
		if (call.timeout != null) {
			call.timeout.cancel(false);
		}

		JsonObject ended = packet("call_ended");
		ended.addProperty("reason", reason);
		send(call.caller, ended);
		send(call.callee, ended);
	}

	// ---- helpers ----

	private static JsonObject packet(String type) {
		JsonObject o = new JsonObject();
		o.addProperty("t", type);
		return o;
	}

	private static String string(JsonObject o, String key) {
		return o.get(key).getAsString();
	}

	private static boolean send(Session session, JsonObject o) {
		if (!session.socket.isOpen()) {
			return false;
		}

		session.socket.send(GSON.toJson(o));
		return true;
	}

	private static void error(Session session, String text) {
		JsonObject o = packet("error");
		o.addProperty("text", text);
		send(session, o);
	}

	private static void info(Session session, String text) {
		JsonObject o = packet("info");
		o.addProperty("text", text);
		send(session, o);
	}

	private void saveQuietly() {
		try {
			synchronized (this) {
				store.saveIfChanged();
			}
		} catch (Exception e) {
			System.err.println("Could not save relay data: " + e);
		}
	}
}

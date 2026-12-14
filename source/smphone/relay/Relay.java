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
	/** The built-in pretend friends (see TestFriend). */
	private final java.util.Set<String> botUuids = java.util.concurrent.ConcurrentHashMap.newKeySet();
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
		/** Whether this person has their phone out, and how they took it out ("flip", "spin", "toss" or ""). */
		boolean phoneOut;
		String trick = "";
		/** The group call this person is in, their seat in it, and whether their camera is on. */
		Room room;
		int seat = -1;
		boolean camera = true;
		/** The players near this person in their game, whose phones they want to see. */
		java.util.Set<String> watching = new java.util.HashSet<>();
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

			leaveRoom(session);

			if (session.uuid != null && online.get(session.uuid) == session) {
				online.remove(session.uuid);
				if (session.phoneOut) {
					session.phoneOut = false;
					tellWatchers(session);
				}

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
			if (session.uuid != null && session.room != null) {
				sendToRoom(session, data, size);
				return;
			}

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
					case "call_cam" -> cameraChanged(session, in.has("on") && in.get("on").getAsBoolean());
					case "privacy" -> setPrivacy(session, in);
					case "pose" -> setPose(session, in);
					case "watch" -> watch(session, in.getAsJsonArray("uuids"));
					case "group_new" -> newGroup(session, string(in, "name"), in.getAsJsonArray("members"));
					case "group_add" -> addToGroup(session, groupId(in), string(in, "uuid"));
					case "group_leave" -> leaveGroup(session, groupId(in));
					case "group_rename" -> renameGroup(session, groupId(in), string(in, "name"));
					case "groups_restore" -> restoreGroups(session, in.getAsJsonArray("groups"));
					case "gcall" -> startGroupCall(session, groupId(in), in.has("video") && in.get("video").getAsBoolean());
					case "gcall_join" -> joinGroupCall(session, groupId(in));
					case "gcall_leave" -> leaveRoom(session);
					case "gcall_video" -> {
						if (session.room != null && !session.room.video) {
							session.room.video = true;
							sendRoom(session.room);
						}
					}
					case "gcall_cam" -> {
						if (session.room != null) {
							session.camera = in.has("on") && in.get("on").getAsBoolean();
							sendRoom(session.room);
						}
					}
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
			String bot = UUID.nameUUIDFromBytes(("SMPhoneBot:" + name).getBytes(StandardCharsets.UTF_8)).toString();
			botUuids.add(bot);
			finishAuth(session, bot, name);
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

			leaveRoom(old);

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
			if (other != null && !me.friends.contains(uuid) && (other.claims.contains(me.uuid) || other.friends.contains(me.uuid) || botUuids.contains(uuid))) {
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
		if (to.startsWith("g:")) {
			boolean clip = kind.equals("clip");
			boolean photo = kind.equals("photo") || clip;
			int max = clip ? MAX_CLIP : photo ? MAX_PHOTO : MAX_TEXT;
			if (!photo && !kind.equals("text") && !kind.equals("game") && !kind.equals("react") || id.length() > 64 || body.isEmpty() || body.length() > max) {
				error(session, "That message is too big to send");
				return;
			}

			groupMessage(session, to, id, kind, body, photo);
			return;
		}

		if (!me.friends.contains(to)) {
			JsonObject fail = packet("msg_fail");
			fail.addProperty("id", id);
			send(session, fail);
			return;
		}

		Store.User them = store.get(to);
		// Poof snaps are photos too: they follow the same "who may send me photos" setting.
		if ((kind.equals("photo") || kind.equals("snap") || kind.equals("post")) && them != null && "nobody".equals(them.photosFrom)) {
			JsonObject fail = packet("msg_fail");
			fail.addProperty("id", id);
			fail.addProperty("reason", "photos_off");
			send(session, fail);
			return;
		}

		boolean clip = kind.equals("clip");
		boolean photo = kind.equals("photo") || kind.equals("snap") || kind.equals("post") || clip; // all big, so all count towards the inbox's photo limit
		int max = clip ? MAX_CLIP : photo ? MAX_PHOTO : MAX_TEXT;
		// "snapnote" tells a friend their snap was opened, or screenshotted; "postnote" likes or comments on a Glimpse post.
		if (!photo && !kind.equals("text") && !kind.equals("game") && !kind.equals("snapnote") && !kind.equals("react") && !kind.equals("postnote") || id.length() > 64 || body.isEmpty() || body.length() > max) {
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

	// ---- privacy ----

	/** Who may send you photos: your friends, or nobody. */
	private void setPrivacy(Session session, JsonObject in) {
		Store.User me = store.get(session.uuid);
		me.photosFrom = in.has("photos") && "nobody".equals(in.get("photos").getAsString()) ? "nobody" : "friends";
		store.changed();
	}

	// ---- phones in hand ----

	/** Your phone came out or went away. Players near you who also have the mod then see it in your hand. */
	private void setPose(Session session, JsonObject in) {
		boolean out = in.has("out") && in.get("out").getAsBoolean();
		String trick = in.has("trick") ? in.get("trick").getAsString() : "";
		if (trick.length() > 12) {
			trick = "";
		}

		if (out == session.phoneOut && trick.equals(session.trick)) {
			return;
		}

		session.phoneOut = out;
		session.trick = trick;
		tellWatchers(session);
	}

	private void tellWatchers(Session session) {
		JsonObject pose = posePacket(session);
		for (Session other : online.values()) {
			if (other != session && other.watching.contains(session.uuid)) {
				send(other, pose);
			}
		}
	}

	private static JsonObject posePacket(Session session) {
		JsonObject pose = packet("pose");
		pose.addProperty("uuid", session.uuid);
		pose.addProperty("out", session.phoneOut);
		pose.addProperty("trick", session.trick);
		return pose;
	}

	/** The players near you right now (up to 64). You hear whenever one of them takes their phone out or puts it away. */
	private void watch(Session session, JsonArray uuids) {
		java.util.Set<String> next = new java.util.HashSet<>();
		for (int i = 0; i < uuids.size() && next.size() < 64; i++) {
			String uuid = uuids.get(i).getAsString();
			if (uuid.length() <= 40 && !uuid.equals(session.uuid)) {
				next.add(uuid);
			}
		}

		java.util.Set<String> added = new java.util.HashSet<>(next);
		added.removeAll(session.watching);
		session.watching = next;
		for (String uuid : added) {
			Session other = online.get(uuid);
			if (other != null && other.phoneOut) {
				send(session, posePacket(other));
			}
		}
	}

	// ---- calls ----

	private void startCall(Session session, String to, boolean video) {
		Session target = online.get(to);
		Store.User me = store.get(session.uuid);
		if (!me.friends.contains(to) || session.call != null || session.room != null) {
			return;
		}

		if (target == null || target.call != null || target.room != null) {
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

	/** Tells the other person in a video call that your camera went off or came back on. */
	private void cameraChanged(Session session, boolean on) {
		Call call = session.call;
		if (call == null || !call.connected) {
			return;
		}

		JsonObject camera = packet("call_cam");
		camera.addProperty("on", on);
		send(call.other(session), camera);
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

	// ---- groups ----

	static final int MAX_GROUP = 12;
	static final int MAX_GROUPS_EACH = 30;
	static final int MAX_ROOM = 6;

	/** A group call: up to six people from one group, each in a numbered seat so phones know whose voice is whose. */
	private static final class Room {
		final String group;
		boolean video;
		final Session[] seats = new Session[MAX_ROOM];
		/** Who was rung and hasn't joined yet. */
		final java.util.Set<String> rung = new java.util.HashSet<>();
		ScheduledFuture<?> ringing;

		Room(String group, boolean video) {
			this.group = group;
			this.video = video;
		}

		boolean empty() {
			for (Session seat : seats) {
				if (seat != null) {
					return false;
				}
			}

			return true;
		}
	}

	private final Map<String, Room> rooms = new HashMap<>();

	private static String groupName(String typed) {
		String name = typed.strip().replaceAll("\\s+", " ");
		return name.isEmpty() ? "Group" : name.length() > 24 ? name.substring(0, 24) : name;
	}

	/** Everyone a member's messages reach: the members, and people still to come back after a wipe who are their friends. */
	private java.util.Set<String> recipients(Store.Group group, String from) {
		java.util.Set<String> to = new java.util.LinkedHashSet<>(group.members);
		Store.User sender = store.get(from);
		for (String uuid : group.pending) {
			if (sender != null && sender.friends.contains(uuid)) {
				to.add(uuid);
			}
		}

		to.remove(from);
		return to;
	}

	private void newGroup(Session session, String name, JsonArray members) {
		Store.User me = store.get(session.uuid);
		if (store.groupsOf(session.uuid).size() >= MAX_GROUPS_EACH) {
			error(session, "You're in too many groups. Leave one first");
			return;
		}

		Store.Group group = store.newGroup(UUID.randomUUID().toString().replace("-", "").substring(0, 16), groupName(name), session.uuid);
		group.members.add(session.uuid);
		for (int i = 0; i < members.size() && group.members.size() < MAX_GROUP; i++) {
			String uuid = members.get(i).getAsString();
			if (me.friends.contains(uuid)) {
				group.members.add(uuid);
			}
		}

		if (group.members.size() < 2) {
			store.removeGroup(group.id);
			error(session, "Pick at least one friend for the group");
			return;
		}

		groupEvent(session, group, me.name + " made the group");
		tellGroup(group);
	}

	/** Any member can add one of their own friends. */
	private void addToGroup(Session session, String id, String uuid) {
		Store.Group group = store.group(id);
		Store.User me = store.get(session.uuid);
		Store.User them = store.get(uuid);
		if (group == null || !group.members.contains(session.uuid) || them == null || !me.friends.contains(uuid) || group.members.contains(uuid)) {
			return;
		}

		if (group.members.size() >= MAX_GROUP) {
			error(session, "Groups can have up to " + MAX_GROUP + " people");
			return;
		}

		group.pending.remove(uuid);
		group.members.add(uuid);
		store.changed();
		groupEvent(session, group, me.name + " added " + them.name);
		tellGroup(group);
	}

	private void leaveGroup(Session session, String id) {
		Store.Group group = store.group(id);
		if (group == null || !group.members.remove(session.uuid) && !group.pending.remove(session.uuid)) {
			sendGroups(session.uuid);
			return;
		}

		group.pending.remove(session.uuid);
		if (session.room != null && session.room.group.equals(id)) {
			leaveRoom(session);
		}

		if (group.members.isEmpty()) {
			store.removeGroup(id);
		} else {
			if (session.uuid.equals(group.owner)) {
				group.owner = group.members.iterator().next();
			}

			store.changed();
			groupEvent(session, group, store.get(session.uuid).name + " left");
			tellGroup(group);
		}

		sendGroups(session.uuid);
	}

	private void renameGroup(Session session, String id, String name) {
		Store.Group group = store.group(id);
		if (group == null || !group.members.contains(session.uuid)) {
			return;
		}

		group.name = groupName(name);
		store.changed();
		groupEvent(session, group, store.get(session.uuid).name + " named the group " + group.name);
		tellGroup(group);
	}

	/**
	 * Free hosts can wipe the relay's files, so every phone keeps its groups and sends them after logging in. A group the
	 * relay has forgotten comes back with just that person in it; the others it lists join again when their own phones
	 * say so. Nobody can put themselves into a group the relay still knows.
	 */
	private void restoreGroups(Session session, JsonArray list) {
		java.util.Set<Store.Group> changed = new java.util.LinkedHashSet<>();
		for (int i = 0; i < Math.min(list.size(), MAX_GROUPS_EACH); i++) {
			JsonObject claim = list.get(i).getAsJsonObject();
			String id = string(claim, "id");
			if (id.isEmpty() || id.length() > 40) {
				continue;
			}

			Store.Group group = store.group(id);
			if (group == null) {
				group = store.newGroup(id, groupName(string(claim, "name")), session.uuid);
				group.members.add(session.uuid);
				JsonArray members = claim.getAsJsonArray("members");
				for (int j = 0; j < Math.min(members.size(), MAX_GROUP); j++) {
					String uuid = members.get(j).getAsString();
					if (!uuid.equals(session.uuid) && uuid.length() <= 40) {
						group.pending.add(uuid);
					}
				}

				changed.add(group);
			} else if (group.pending.remove(session.uuid)) {
				group.members.add(session.uuid);
				changed.add(group);
			}
		}

		store.changed();
		for (Store.Group group : changed) {
			tellGroup(group);
		}

		sendGroups(session.uuid, true);
	}

	/** A line like "Alex added Sam" in the group's chat. */
	private void groupEvent(Session session, Store.Group group, String text) {
		JsonObject out = groupMessagePacket(session, group, UUID.randomUUID().toString(), "text", text);
		out.addProperty("event", true);
		for (String uuid : group.members) {
			Session target = online.get(uuid);
			if (!(target != null && send(target, out))) {
				store.enqueue(uuid, out, false);
			}
		}
	}

	private JsonObject groupMessagePacket(Session session, Store.Group group, String id, String kind, String body) {
		JsonObject out = packet("msg");
		out.addProperty("from", session.uuid);
		out.addProperty("name", store.get(session.uuid).name);
		out.addProperty("group", "g:" + group.id);
		out.addProperty("gname", group.name);
		out.addProperty("id", id);
		out.addProperty("kind", kind);
		out.addProperty("body", body);
		out.addProperty("time", System.currentTimeMillis());
		return out;
	}

	private void groupMessage(Session session, String to, String id, String kind, String body, boolean photo) {
		Store.Group group = store.group(to.substring(2));
		if (group == null || !group.members.contains(session.uuid)) {
			JsonObject fail = packet("msg_fail");
			fail.addProperty("id", id);
			fail.addProperty("reason", "not_in_group");
			send(session, fail);
			return;
		}

		JsonObject out = groupMessagePacket(session, group, id, kind, body);
		boolean delivered = false;
		for (String uuid : recipients(group, session.uuid)) {
			Store.User them = store.get(uuid);
			if (them == null || photo && "nobody".equals(them.photosFrom)) {
				continue;
			}

			Session target = online.get(uuid);
			if (target != null && send(target, out)) {
				delivered = true;
			} else {
				store.enqueue(uuid, out, photo);
			}
		}

		JsonObject ack = packet("msg_ack");
		ack.addProperty("id", id);
		ack.addProperty("delivered", delivered);
		send(session, ack);
	}

	/** Tells every member who is in the group now. */
	private void tellGroup(Store.Group group) {
		for (String uuid : group.members) {
			sendGroups(uuid);
		}
	}

	private void sendGroups(String uuid) {
		sendGroups(uuid, false);
	}

	/** @param restored whether this answers the phone's own list of groups, after which the phone trusts it fully */
	private void sendGroups(String uuid, boolean restored) {
		Session session = online.get(uuid);
		if (session == null) {
			return;
		}

		JsonArray list = new JsonArray();
		for (Store.Group group : store.groupsOf(uuid)) {
			JsonObject g = new JsonObject();
			g.addProperty("id", "g:" + group.id);
			g.addProperty("name", group.name);
			g.addProperty("owner", group.owner);
			java.util.Set<String> everyone = new java.util.LinkedHashSet<>(group.members);
			everyone.addAll(group.pending);
			g.add("members", people(everyone));
			Room room = rooms.get(group.id);
			g.addProperty("calling", room != null);
			list.add(g);
		}

		JsonObject out = packet("groups");
		out.add("list", list);
		out.addProperty("restored", restored);
		send(session, out);
	}

	// ---- group calls ----

	private void startGroupCall(Session session, String id, boolean video) {
		Store.Group group = store.group(id);
		if (group == null || !group.members.contains(session.uuid) || session.call != null || session.room != null) {
			return;
		}

		Room room = rooms.get(id);
		boolean fresh = room == null;
		if (fresh) {
			room = new Room(id, video);
			rooms.put(id, room);
		}

		if (!sitDown(session, room)) {
			return;
		}

		if (!fresh) {
			return; // a call was already going: this just joins it
		}

		Store.User me = store.get(session.uuid);
		for (String uuid : recipients(group, session.uuid)) {
			Session target = online.get(uuid);
			if (target == null || target.call != null || target.room != null) {
				continue;
			}

			room.rung.add(uuid);
			JsonObject ring = packet("gring");
			ring.addProperty("group", "g:" + id);
			ring.addProperty("name", group.name);
			ring.addProperty("from", session.uuid);
			ring.addProperty("fromName", me.name);
			ring.addProperty("video", video);
			send(target, ring);
		}

		Room ringing = room;
		room.ringing = timer.schedule(() -> {
			synchronized (this) {
				stopRinging(ringing);
			}
		}, RING_SECONDS, TimeUnit.SECONDS);
		tellGroup(group);
	}

	private void joinGroupCall(Session session, String id) {
		Store.Group group = store.group(id);
		Room room = rooms.get(id);
		if (group == null || room == null || !group.members.contains(session.uuid) && !group.pending.contains(session.uuid)
			|| session.call != null || session.room != null) {
			JsonObject gone = packet("gring_end");
			gone.addProperty("group", "g:" + id);
			send(session, gone);
			return;
		}

		room.rung.remove(session.uuid);
		sitDown(session, room);
	}

	private boolean sitDown(Session session, Room room) {
		for (int i = 0; i < MAX_ROOM; i++) {
			if (room.seats[i] == null) {
				room.seats[i] = session;
				session.room = room;
				session.seat = i;
				session.camera = true;
				sendRoom(room);
				return true;
			}
		}

		error(session, "That call is full");
		return false;
	}

	private void leaveRoom(Session session) {
		Room room = session.room;
		if (room == null) {
			return;
		}

		room.seats[session.seat] = null;
		session.room = null;
		session.seat = -1;
		if (room.empty()) {
			rooms.remove(room.group);
			stopRinging(room);
			Store.Group group = store.group(room.group);
			if (group != null) {
				tellGroup(group);
			}
		} else {
			sendRoom(room);
		}
	}

	/** Stops ringing the people who haven't joined. */
	private void stopRinging(Room room) {
		if (room.ringing != null) {
			room.ringing.cancel(false);
			room.ringing = null;
		}

		for (String uuid : room.rung) {
			Session target = online.get(uuid);
			if (target != null) {
				JsonObject gone = packet("gring_end");
				gone.addProperty("group", "g:" + room.group);
				send(target, gone);
			}
		}

		room.rung.clear();
	}

	/** Tells everyone in the call who is there, in which seat, and whose camera is on. */
	private void sendRoom(Room room) {
		JsonArray people = new JsonArray();
		for (int i = 0; i < MAX_ROOM; i++) {
			Session seat = room.seats[i];
			if (seat != null) {
				JsonObject person = new JsonObject();
				person.addProperty("seat", i);
				person.addProperty("uuid", seat.uuid);
				person.addProperty("name", store.get(seat.uuid).name);
				person.addProperty("camera", seat.camera);
				people.add(person);
			}
		}

		JsonObject out = packet("groom");
		out.addProperty("group", "g:" + room.group);
		out.addProperty("video", room.video);
		out.add("people", people);
		for (Session seat : room.seats) {
			if (seat != null) {
				send(seat, out);
			}
		}
	}

	/** Sound and pictures in a group call go to everyone else in it, marked with the sender's seat. */
	private void sendToRoom(Session session, ByteBuffer data, int size) {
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
		ByteBuffer marked = ByteBuffer.allocate(size + 2);
		marked.put((byte)(video ? 5 : 4));
		marked.put((byte)session.seat);
		marked.put(data.duplicate());
		marked.flip();
		for (Session seat : session.room.seats) {
			if (seat != null && seat != session && seat.socket.isOpen() && !(video && seat.socket.hasBufferedData())) {
				seat.socket.send(marked.duplicate());
			}
		}
	}

	// ---- helpers ----

	private static JsonObject packet(String type) {
		JsonObject o = new JsonObject();
		o.addProperty("t", type);
		return o;
	}

	/** A group's id from a request, with or without the "g:" phones put in front of it. */
	private static String groupId(JsonObject o) {
		String id = string(o, "group");
		return id.startsWith("g:") ? id.substring(2) : id;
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

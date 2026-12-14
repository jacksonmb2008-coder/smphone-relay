package smphone.relay;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.awt.Color;
import java.awt.Font;
import java.awt.GradientPaint;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.nio.ByteBuffer;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import javax.imageio.ImageIO;
import org.java_websocket.client.WebSocketClient;
import org.java_websocket.handshake.ServerHandshake;

/**
 * A pretend player for trying the phone alone on a dev relay. It accepts every friend request, answers texts,
 * picks up calls, streams a moving picture and plays your own voice back to you. Text it "call me" and it rings you.
 */
public final class TestFriend extends WebSocketClient {
	private static final Gson GSON = new Gson();
	private final String name;
	/** Set when the bot runs inside the online relay, which lets it in with this instead of a Minecraft account. */
	private final String secret;
	private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor();
	private volatile boolean inCall;
	/** In a group call, and whether it's FaceTime. */
	private volatile boolean inRoom;
	private volatile boolean roomVideo;
	/** Whether a real player has been on this group call yet. */
	private volatile boolean sawPlayer;
	private volatile String myUuid = "";
	private volatile boolean video;
	private int frame;
	/** Set while the bot has gone offline on purpose; it comes back after a while. */
	private volatile boolean away;
	static final int AWAY_SECONDS = 20;

	public TestFriend(URI relay, String name) {
		this(relay, name, null);
	}

	public TestFriend(URI relay, String name, String secret) {
		super(relay);
		this.name = name;
		this.secret = secret;
		timer.scheduleWithFixedDelay(this::sendPicture, 0, 150, TimeUnit.MILLISECONDS);
	}

	public static void main(String[] args) throws Exception {
		System.setProperty("java.awt.headless", "true");
		String relay = args.length > 0 ? args[0] : "ws://127.0.0.1:8765";
		String name = args.length > 1 ? args[1] : "TestFriend";
		TestFriend friend = new TestFriend(URI.create(relay), name);
		if (!friend.connectBlocking(10, TimeUnit.SECONDS)) {
			System.err.println("Could not reach the relay at " + relay + ". Start it first.");
			System.exit(1);
		}
	}

	/** Starts the bot inside the relay, so players can try every feature with no friends online. */
	static void startBuiltIn(int port, String secret) {
		new TestFriend(URI.create("ws://127.0.0.1:" + port), "TestFriend", secret).connect();
		// A second one, so there's someone to make a group with.
		new TestFriend(URI.create("ws://127.0.0.1:" + port), "TestBuddy", secret).connect();
	}

	private void say(String type, String... pairs) {
		JsonObject o = new JsonObject();
		o.addProperty("t", type);
		for (int i = 0; i < pairs.length; i += 2) {
			o.addProperty(pairs[i], pairs[i + 1]);
		}

		send(GSON.toJson(o));
	}

	/** Plays its move in a chess game a friend sent (not very well: it only looks two moves ahead). */
	/** Tic-tac-toe: wins if it can, blocks you if it must, else takes the middle or a random square. */
	private void playTtt(String from, String body) {
		String[] parts = body.split("\\|", -1);
		if (parts.length != 4 || !parts[3].matches("[XO.]{9}")) {
			return;
		}

		char[] board = parts[3].toCharArray();
		char me = parts[2].equals(myUuid) ? 'X' : 'O';
		char them = me == 'X' ? 'O' : 'X';
		long xs = parts[3].chars().filter(c -> c == 'X').count();
		long os = parts[3].chars().filter(c -> c == 'O').count();
		char toMove = xs == os ? 'X' : 'O';
		if (toMove != me || tttOver(board)) {
			return;
		}

		int move = tttFinish(board, me);
		if (move < 0) {
			move = tttFinish(board, them);
		}

		if (move < 0 && board[4] == '.') {
			move = 4;
		}

		if (move < 0) {
			java.util.List<Integer> free = new java.util.ArrayList<>();
			for (int i = 0; i < 9; i++) {
				if (board[i] == '.') {
					free.add(i);
				}
			}

			move = free.get(new java.util.Random().nextInt(free.size()));
		}

		board[move] = me;
		String next = parts[0] + "|" + parts[1] + "|" + parts[2] + "|" + new String(board);
		timer.schedule(() -> say("msg", "to", from, "id", UUID.randomUUID().toString(), "kind", "game", "body", next), 1, TimeUnit.SECONDS);
	}

	private static final int[][] TTT_LINES = {{0, 1, 2}, {3, 4, 5}, {6, 7, 8}, {0, 3, 6}, {1, 4, 7}, {2, 5, 8}, {0, 4, 8}, {2, 4, 6}};

	/** The square that completes a line for {@code mark}, or -1. */
	private static int tttFinish(char[] board, char mark) {
		for (int[] line : TTT_LINES) {
			int mine = 0;
			int empty = -1;
			for (int i : line) {
				if (board[i] == mark) {
					mine++;
				} else if (board[i] == '.') {
					empty = i;
				}
			}

			if (mine == 2 && empty >= 0) {
				return empty;
			}
		}

		return -1;
	}

	private static boolean tttOver(char[] board) {
		for (int[] line : TTT_LINES) {
			if (board[line[0]] != '.' && board[line[0]] == board[line[1]] && board[line[1]] == board[line[2]]) {
				return true;
			}
		}

		return new String(board).indexOf('.') < 0;
	}

	private void playChess(String from, String body) {
		ChessMatch match = ChessMatch.parse(body);
		if (match == null) {
			return;
		}

		boolean iAmWhite = !match.white().equals(from);
		ChessRules position = match.position();
		if (match.ended()) {
			if (match.moves().size() > 0 || !match.resigned().isEmpty()) {
				text(from, "Good game! Open Chess and tap me to play again");
			}

			return;
		}

		if (position.whiteToMove != iAmWhite) {
			return;
		}

		timer.schedule(() -> {
			ChessRules.Move move = position.bestMove(2, new java.util.Random());
			if (move != null) {
				say("msg", "to", from, "id", UUID.randomUUID().toString(), "kind", "game", "body", match.with(move).toString());
			}
		}, 1500, TimeUnit.MILLISECONDS);
	}

	/** Commands for trying phone features with a friend. Returns false for anything else. */
	private boolean handleTrick(String from, String body) {
		switch (body) {
			case "send me a photo" -> {
				try {
					timer.schedule(() -> sendPhoto(from), 1, TimeUnit.SECONDS);
					text(from, "Sending you one!");
				} catch (Exception e) {
					text(from, "Couldn't take a photo");
				}
			}
			case "photos off", "photos on" -> {
				JsonObject privacy = new JsonObject();
				privacy.addProperty("t", "privacy");
				privacy.addProperty("photos", body.equals("photos off") ? "nobody" : "friends");
				send(GSON.toJson(privacy));
				text(from, body.equals("photos off") ? "OK, nobody can send me photos now. Say \"photos on\" to undo." : "OK, friends can send me photos again.");
			}
			case "phone out", "phone flip", "phone spin", "phone toss", "phone twirl", "phone away" -> {
				JsonObject pose = new JsonObject();
				pose.addProperty("t", "pose");
				pose.addProperty("out", !body.equals("phone away"));
				pose.addProperty("trick", body.equals("phone flip") ? "flip" : body.equals("phone spin") ? "spin" : body.equals("phone toss") ? "toss" : body.equals("phone twirl") ? "twirl" : "");
				send(GSON.toJson(pose));
				text(from, body.equals("phone away") ? "Put my phone away." : "Took my phone out.");
			}
			default -> {
				return false;
			}
		}

		return true;
	}

	/** Group chats: it answers people (never another bot, so two of them can't talk forever) and can start a call. */
	private void groupMessage(JsonObject in) {
		String group = in.get("group").getAsString();
		String fromName = in.get("name").getAsString();
		String body = in.get("body").getAsString().trim().toLowerCase(java.util.Locale.ROOT);
		if (in.get("from").getAsString().equals(myUuid) || fromName.startsWith("Test") || in.has("event") && in.get("event").getAsBoolean() || in.get("kind").getAsString().equals("react")) {
			return;
		}

		if (in.get("kind").getAsString().equals("photo")) {
			say("msg", "to", group, "id", UUID.randomUUID().toString(), "kind", "text", "body", name + " likes the photo!");
		} else if (body.contains("call us")) {
			JsonObject call = new JsonObject();
			call.addProperty("t", "gcall");
			call.addProperty("group", group);
			call.addProperty("video", !body.contains("voice"));
			timer.schedule(() -> send(GSON.toJson(call)), 1, TimeUnit.SECONDS);
			// Hang up if nobody picks up.
			timer.schedule(() -> {
				if (!sawPlayer) {
					inRoom = false;
					say("gcall_leave");
				}
			}, 35, TimeUnit.SECONDS);
		} else if (body.equals("leave") || body.equals("leave the group")) {
			say("group_leave", "group", group);
		} else {
			say("msg", "to", group, "id", UUID.randomUUID().toString(), "kind", "text", "body", name + " here! You said: " + in.get("body").getAsString());
		}
	}

	/** Poof: it opens your snap (and screenshots it if your caption asks), then snaps you back. */
	private void gotSnap(String from, String id, String body) {
		String[] parts = body.split("\\|", 4);
		String caption = parts.length > 3 ? parts[3].toLowerCase(java.util.Locale.ROOT) : "";
		timer.schedule(() -> {
			if (caption.contains("screenshot")) {
				say("msg", "to", from, "id", UUID.randomUUID().toString(), "kind", "snapnote", "body", "shot|" + id);
			}

			say("msg", "to", from, "id", UUID.randomUUID().toString(), "kind", "snapnote", "body", "opened|" + id);
		}, 2, TimeUnit.SECONDS);
		timer.schedule(() -> sendSnap(from), 4, TimeUnit.SECONDS);
	}

	/** A snap of a little sunset, like a phone sends one. */
	private void sendSnap(String to) {
		sendSunset(to, false);
	}

	/** A sunset picture, as a Poof snap or as a Glimpse post. */
	private void sendSunset(String to, boolean post) {
		try {
			int w = 540;
			int h = 960;
			BufferedImage image = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
			Graphics2D g = image.createGraphics();
			g.setPaint(new GradientPaint(0, 0, new Color(0x3B2A8F), 0, h * 0.6F, new Color(0xFF8A5B)));
			g.fillRect(0, 0, w, h);
			g.setColor(new Color(0xFFD45C));
			g.fillOval(190, 430, 160, 160);
			g.setColor(new Color(0x2F5D1E));
			g.fillRect(0, (int)(h * 0.6), w, h);
			g.setColor(new Color(0x3E2A1A));
			for (int x = 30; x < w; x += 120) {
				g.fillRect(x, 500, 22, 80);
				g.setColor(new Color(0x24461A));
				g.fillRect(x - 30, 430, 82, 80);
				g.setColor(new Color(0x3E2A1A));
			}

			g.dispose();
			ByteArrayOutputStream out = new ByteArrayOutputStream();
			ImageIO.write(image, "jpg", out);
			String data = java.util.Base64.getEncoder().encodeToString(out.toByteArray());
			if (post) {
				say("msg", "to", to, "id", UUID.randomUUID().toString(), "kind", "post", "body", "post1|" + UUID.randomUUID() + "|" + data + "|Sunset at my base");
				return;
			}

			say("msg", "to", to, "id", UUID.randomUUID().toString(), "kind", "snap", "body", "poof1|5|" + data + "|Sunset from " + name + "!");
		} catch (Exception e) {
			System.err.println("Could not send a snap: " + e);
		}
	}

	/** A photo of a little scene, sent like a phone sends one. */
	private void sendPhoto(String to) {
		try {
			int w = 540;
			int h = 960;
			BufferedImage image = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
			Graphics2D g = image.createGraphics();
			g.setPaint(new GradientPaint(0, 0, new Color(0x7FB2F0), 0, h * 0.6F, new Color(0xCFE6FF)));
			g.fillRect(0, 0, w, h);
			g.setColor(new Color(0xFFE27A));
			g.fillOval(360, 120, 110, 110);
			g.setColor(new Color(0x5DA130));
			g.fillRect(0, (int)(h * 0.62), w, h);
			g.setColor(new Color(0x79553A));
			g.fillRect(0, (int)(h * 0.66), w, h);
			g.setColor(new Color(0x4A7A1E));
			g.fillRect(90, 380, 120, 190);
			g.setColor(new Color(0x6B4A2D));
			g.fillRect(135, 570, 30, 30);
			g.setColor(Color.WHITE);
			g.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 40));
			g.drawString("Hi from " + name + "!", 60, 820);
			g.dispose();
			ByteArrayOutputStream out = new ByteArrayOutputStream();
			ImageIO.write(image, "jpg", out);
			say("msg", "to", to, "id", UUID.randomUUID().toString(), "kind", "photo", "body", java.util.Base64.getEncoder().encodeToString(out.toByteArray()));
		} catch (Exception e) {
			System.err.println("Could not send a photo: " + e);
		}
	}

	private void text(String to, String body) {
		say("msg", "to", to, "id", UUID.randomUUID().toString(), "kind", "text", "body", body);
	}

	@Override
	public void onMessage(String message) {
		JsonObject in = JsonParser.parseString(message).getAsJsonObject();
		switch (in.get("t").getAsString()) {
			case "challenge" -> {
				if (secret != null) {
					say("auth", "name", name, "bot", secret);
					return;
				}

				if (!in.get("dev").getAsBoolean()) {
					System.err.println("The test friend only works with a relay started with --dev");
					System.exit(1);
				}

				say("auth", "name", name);
			}
			case "ready" -> {
				myUuid = in.get("uuid").getAsString();
				System.out.println(name + " is online. Add \"" + name + "\" in your phone's Contacts.");
			}
			case "contacts" -> {
				JsonArray requests = in.getAsJsonArray("requests");
				for (JsonElement e : requests) {
					String uuid = e.getAsJsonObject().get("uuid").getAsString();
					say("friend_accept", "uuid", uuid);
					text(uuid, "Hey! Text me \"call me\" for FaceTime, \"voice call me\", \"brb\" to see me go offline, \"send me a photo\", \"send me a snap\", or \"photos off\". I play chess too, and I use Poof!");
				}
			}
			case "msg" -> {
				String from = in.get("from").getAsString();
				if (in.has("group")) {
					groupMessage(in);
					return;
				}

				if (in.get("kind").getAsString().equals("snap")) {
					gotSnap(from, in.get("id").getAsString(), in.get("body").getAsString());
					return;
				}

				if (in.get("kind").getAsString().equals("snapnote")) {
					return;
				}

				if (in.get("kind").getAsString().equals("post")) {
					// A Glimpse post: a like, then a comment.
					String[] parts = in.get("body").getAsString().split("\\|", 3);
					if (parts.length >= 2) {
						timer.schedule(() -> say("msg", "to", from, "id", UUID.randomUUID().toString(), "kind", "postnote", "body", "like|" + parts[1]), 1, TimeUnit.SECONDS);
						timer.schedule(() -> say("msg", "to", from, "id", UUID.randomUUID().toString(), "kind", "postnote", "body", "comment|" + parts[1] + "|Love this one!"), 2, TimeUnit.SECONDS);
					}

					return;
				}

				if (in.get("kind").getAsString().equals("postnote")) {
					return;
				}

				if (in.get("body").getAsString().trim().equalsIgnoreCase("post something")) {
					sendSunset(from, true);
					return;
				}

				if (in.get("kind").getAsString().equals("react")) {
					// Says which emoji you reacted with, so you can see it arrived.
					String[] parts = in.get("body").getAsString().split("\\|", 2);
					text(from, parts.length < 2 || parts[1].isEmpty() ? "You took your reaction back" : "You reacted " + parts[1]);
					return;
				}

				if (in.get("kind").getAsString().equals("text") && in.get("body").getAsString().toLowerCase(java.util.Locale.ROOT).contains("react")) {
					// "React to this": a heart on your message.
					String id = in.get("id").getAsString();
					timer.schedule(() -> say("msg", "to", from, "id", UUID.randomUUID().toString(), "kind", "react", "body", id + "|\u2764"), 1, TimeUnit.SECONDS);
					return;
				}

				if (in.get("body").getAsString().trim().equalsIgnoreCase("send me a snap")) {
					sendSnap(from);
					return;
				}

				if (in.get("kind").getAsString().equals("game") && in.get("body").getAsString().startsWith("ttt1|")) {
					playTtt(from, in.get("body").getAsString());
				} else if (in.get("kind").getAsString().equals("game")) {
					playChess(from, in.get("body").getAsString());
				} else 				if (in.get("kind").getAsString().equals("photo")) {
					text(from, "Nice photo!");
				} else if (in.get("kind").getAsString().equals("clip")) {
					text(from, "Got your video message!");
				} else if (handleTrick(from, in.get("body").getAsString().trim().toLowerCase(java.util.Locale.ROOT))) {
					// Phone tricks, photos and privacy, for trying the phone with a friend.
				} else if (in.get("body").getAsString().trim().equalsIgnoreCase("brb")) {
					// Goes offline for a bit, so you can try calling a friend who isn't playing.
					text(from, "Going offline for " + AWAY_SECONDS + " seconds. Call me to leave a video message!");
					away = true;
					timer.schedule(() -> close(), 500, TimeUnit.MILLISECONDS);
				} else if (in.get("body").getAsString().toLowerCase().contains("call me")) {
					JsonObject call = new JsonObject();
					call.addProperty("t", "call");
					call.addProperty("to", from);
					call.addProperty("video", !in.get("body").getAsString().toLowerCase().contains("voice"));
					timer.schedule(() -> send(GSON.toJson(call)), 1, TimeUnit.SECONDS);
				} else {
					text(from, "You said: " + in.get("body").getAsString().substring(0, Math.min(200, in.get("body").getAsString().length())));
				}
			}
			case "ring" -> timer.schedule(() -> say("call_accept"), 1500, TimeUnit.MILLISECONDS);
			case "call_started" -> {
				video = in.get("video").getAsBoolean();
				inCall = true;
			}
			case "call_video" -> video = true;
			case "call_ended" -> inCall = false;
			// Group calls: it joins when rung, and leaves once it's the only one left.
			case "gring" -> {
				String group = in.get("group").getAsString();
				timer.schedule(() -> say("gcall_join", "group", group), 1500, TimeUnit.MILLISECONDS);
			}
			case "groom" -> {
				JsonArray people = in.getAsJsonArray("people");
				boolean me = false;
				boolean player = false;
				for (JsonElement p : people) {
					JsonObject o = p.getAsJsonObject();
					me |= o.get("uuid").getAsString().equals(myUuid);
					player |= !o.get("name").getAsString().startsWith("Test");
				}

				roomVideo = in.get("video").getAsBoolean();
				inRoom = me && people.size() > 1;
				sawPlayer |= player;
				if (me && sawPlayer && !player) {
					// Every real player has gone: the bots don't stay on a call with just each other.
					sawPlayer = false;
					inRoom = false;
					say("gcall_leave");
				}
			}
			default -> {
			}
		}
	}

	@Override
	public void onMessage(ByteBuffer data) {
		byte kind = data.get(data.position());
		if (inRoom && kind == 4 && data.remaining() > 3) {
			// Someone's voice in a group call: send it back, so everyone hears it twice.
			ByteBuffer voice = data.duplicate();
			voice.position(voice.position() + 2);
			send(voice);
			return;
		}

		if (inCall && (kind == 1 || kind == 3)) {
			send(data); // your voice, straight back to you
		}
	}

	private void sendPicture() {
		if (!(inCall && video || inRoom && roomVideo) || !isOpen()) {
			return;
		}

		try {
			int w = 144;
			int h = 256;
			BufferedImage image = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
			Graphics2D g = image.createGraphics();
			float hue = frame % 200 / 200F;
			g.setPaint(new GradientPaint(0, 0, Color.getHSBColor(hue, 0.6F, 0.9F), w, h, Color.getHSBColor(hue + 0.3F, 0.8F, 0.4F)));
			g.fillRect(0, 0, w, h);
			int bounce = (int)(Math.abs(Math.sin(frame / 8.0)) * 70);
			g.setColor(new Color(0xF2C9A0));
			g.fillRect(42, 130 - bounce, 60, 60);
			g.setColor(new Color(0x4A2F1B));
			g.fillRect(42, 130 - bounce, 60, 16);
			g.setColor(Color.WHITE);
			g.fillRect(52, 156 - bounce, 12, 8);
			g.fillRect(80, 156 - bounce, 12, 8);
			g.setColor(new Color(0x3A4FC0));
			g.fillRect(58, 156 - bounce, 6, 8);
			g.fillRect(80, 156 - bounce, 6, 8);
			g.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 14));
			g.setColor(Color.WHITE);
			g.drawString("frame " + frame++, 36, 225);
			g.dispose();
			ByteArrayOutputStream out = new ByteArrayOutputStream();
			out.write(2);
			ImageIO.write(image, "jpg", out);
			send(out.toByteArray());
		} catch (Exception e) {
			System.err.println("Could not send a picture: " + e);
		}
	}

	@Override
	public void onOpen(ServerHandshake handshake) {
	}

	@Override
	public void onClose(int code, String reason, boolean remote) {
		if (secret != null || away) {
			int wait = away ? AWAY_SECONDS : 5;
			away = false;
			// Inside the online relay: come back after a moment.
			timer.schedule(() -> {
				try {
					reconnectBlocking();
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
				}
			}, wait, TimeUnit.SECONDS);
			return;
		}

		System.out.println("Disconnected" + (reason == null || reason.isBlank() ? "" : ": " + reason));
		System.exit(0);
	}

	@Override
	public void onError(Exception e) {
		System.err.println("Test friend error: " + e);
	}
}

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
			case "ready" -> System.out.println(name + " is online. Add \"" + name + "\" in your phone's Contacts.");
			case "contacts" -> {
				JsonArray requests = in.getAsJsonArray("requests");
				for (JsonElement e : requests) {
					String uuid = e.getAsJsonObject().get("uuid").getAsString();
					say("friend_accept", "uuid", uuid);
					text(uuid, "Hey! Text me \"call me\" for FaceTime, \"voice call me\", or \"brb\" to see me go offline. I play chess too!");
				}
			}
			case "msg" -> {
				String from = in.get("from").getAsString();
				if (in.get("kind").getAsString().equals("game")) {
					playChess(from, in.get("body").getAsString());
				} else 				if (in.get("kind").getAsString().equals("photo")) {
					text(from, "Nice photo!");
				} else if (in.get("kind").getAsString().equals("clip")) {
					text(from, "Got your video message!");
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
			default -> {
			}
		}
	}

	@Override
	public void onMessage(ByteBuffer data) {
		byte kind = data.get(data.position());
		if (inCall && (kind == 1 || kind == 3)) {
			send(data); // your voice, straight back to you
		}
	}

	private void sendPicture() {
		if (!inCall || !video || !isOpen()) {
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

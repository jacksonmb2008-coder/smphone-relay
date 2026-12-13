package smphone.relay;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * A chess game between two friends, sent as a message after every move: {@code chess1|id|white's uuid|moves|end}. The
 * moves are two letters each (from and to square), and the end is empty, or {@code r:<uuid>} when someone resigned.
 * Every message holds the whole game, so a lost or repeated message can't muddle it.
 */
record ChessMatch(String id, String white, List<ChessRules.Move> moves, String resigned) {
	private static final String LETTERS = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";
	public static final String PREFIX = "chess1|";

	public static ChessMatch start(String whiteUuid) {
		return new ChessMatch(UUID.randomUUID().toString().substring(0, 8), whiteUuid, List.of(), "");
	}

	/** Reads a game, keeping only the legal moves at its start; null if it isn't a chess game. */
	public static ChessMatch parse(String text) {
		if (text == null || !text.startsWith(PREFIX)) {
			return null;
		}

		String[] parts = text.split("\\|", -1);
		if (parts.length != 5 || parts[1].isEmpty() || parts[1].length() > 16 || parts[2].length() > 40 || parts[3].length() % 2 != 0) {
			return null;
		}

		ChessRules position = ChessRules.start();
		List<ChessRules.Move> moves = new ArrayList<>();
		for (int i = 0; i + 1 < parts[3].length(); i += 2) {
			int from = LETTERS.indexOf(parts[3].charAt(i));
			int to = LETTERS.indexOf(parts[3].charAt(i + 1));
			ChessRules.Move move = new ChessRules.Move(from, to);
			if (from < 0 || to < 0 || !position.legalMoves().contains(move)) {
				break;
			}

			position.play(move);
			moves.add(move);
		}

		String end = parts[4].startsWith("r:") ? parts[4].substring(2) : "";
		return new ChessMatch(parts[1], parts[2], List.copyOf(moves), end);
	}

	@Override
	public String toString() {
		StringBuilder text = new StringBuilder(PREFIX).append(id).append('|').append(white).append('|');
		for (ChessRules.Move m : moves) {
			text.append(LETTERS.charAt(m.from())).append(LETTERS.charAt(m.to()));
		}

		return text.append('|').append(resigned.isEmpty() ? "" : "r:" + resigned).toString();
	}

	public ChessMatch with(ChessRules.Move move) {
		List<ChessRules.Move> more = new ArrayList<>(moves);
		more.add(move);
		return new ChessMatch(id, white, List.copyOf(more), resigned);
	}

	public ChessMatch resign(String who) {
		return new ChessMatch(id, white, moves, who);
	}

	public ChessRules position() {
		ChessRules position = ChessRules.start();
		for (ChessRules.Move m : moves) {
			position.play(m);
		}

		return position;
	}

	/** Whether the game is over: resigned, checkmate or stalemate. */
	public boolean ended() {
		return !resigned.isEmpty() || position().legalMoves().isEmpty();
	}

	/** Whose turn it is (if the game is still going). */
	public boolean turnOf(String uuid) {
		return !ended() && position().whiteToMove == uuid.equals(white);
	}

	/** A few words for a chat bubble or notification, from {@code me}'s side. */
	public String status(String me) {
		ChessRules position = position();
		if (!resigned.isEmpty()) {
			return resigned.equals(me) ? "You resigned" : "They resigned. You win!";
		}

		if (position.legalMoves().isEmpty()) {
			if (!position.inCheck(position.whiteToMove)) {
				return "Stalemate: a draw";
			}

			boolean iLost = position.whiteToMove == me.equals(white);
			return iLost ? "Checkmate. They win" : "Checkmate! You win";
		}

		if (moves.isEmpty() && !me.equals(white)) {
			return "Wants to play. Their move";
		}

		return position.whiteToMove == me.equals(white) ? "Your move" : "Their move";
	}
}

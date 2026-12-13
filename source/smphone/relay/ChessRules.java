package smphone.relay;

import java.util.ArrayList;
import java.util.List;

/** (A copy of the phone mod's chess rules, so TestFriend can play.)
 *
 * The rules of chess, with castling, en passant and promotion (always to a queen). Squares are 0..63, a8 = 0 and
 * h1 = 63. Pieces are 1 pawn, 2 knight, 3 bishop, 4 rook, 5 queen, 6 king; positive is white, negative black.
 */
final class ChessRules {
	static final int PAWN = 1;
	static final int KNIGHT = 2;
	static final int BISHOP = 3;
	static final int ROOK = 4;
	static final int QUEEN = 5;
	static final int KING = 6;
	private static final int[][] KNIGHT_JUMPS = {{1, 2}, {2, 1}, {2, -1}, {1, -2}, {-1, -2}, {-2, -1}, {-2, 1}, {-1, 2}};
	private static final int[][] DIAGONALS = {{1, 1}, {1, -1}, {-1, 1}, {-1, -1}};
	private static final int[][] STRAIGHTS = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};

	record Move(int from, int to) {
	}

	final int[] board = new int[64];
	boolean whiteToMove = true;
	/** White king side, white queen side, black king side, black queen side. */
	final boolean[] castle = {true, true, true, true};
	int enPassant = -1;

	static ChessRules start() {
		ChessRules p = new ChessRules();
		int[] back = {ROOK, KNIGHT, BISHOP, QUEEN, KING, BISHOP, KNIGHT, ROOK};
		for (int c = 0; c < 8; c++) {
			p.board[c] = -back[c];
			p.board[8 + c] = -PAWN;
			p.board[48 + c] = PAWN;
			p.board[56 + c] = back[c];
		}

		return p;
	}

	ChessRules copy() {
		ChessRules p = new ChessRules();
		System.arraycopy(board, 0, p.board, 0, 64);
		p.whiteToMove = whiteToMove;
		System.arraycopy(castle, 0, p.castle, 0, 4);
		p.enPassant = enPassant;
		return p;
	}

	private static boolean on(int c, int r) {
		return c >= 0 && c < 8 && r >= 0 && r < 8;
	}

	/** Whether {@code square} is attacked by the side {@code byWhite}. */
	boolean attacked(int square, boolean byWhite) {
		int c = square % 8;
		int r = square / 8;
		int sign = byWhite ? 1 : -1;
		// Pawns attack diagonally forwards: white pawns from the row below (higher index).
		int pawnRow = r + (byWhite ? 1 : -1);
		for (int dc = -1; dc <= 1; dc += 2) {
			if (on(c + dc, pawnRow) && board[pawnRow * 8 + c + dc] == sign * PAWN) {
				return true;
			}
		}

		for (int[] j : KNIGHT_JUMPS) {
			if (on(c + j[0], r + j[1]) && board[(r + j[1]) * 8 + c + j[0]] == sign * KNIGHT) {
				return true;
			}
		}

		for (int dc = -1; dc <= 1; dc++) {
			for (int dr = -1; dr <= 1; dr++) {
				if ((dc != 0 || dr != 0) && on(c + dc, r + dr) && board[(r + dr) * 8 + c + dc] == sign * KING) {
					return true;
				}
			}
		}

		return slides(c, r, DIAGONALS, sign * BISHOP, sign * QUEEN) || slides(c, r, STRAIGHTS, sign * ROOK, sign * QUEEN);
	}

	private boolean slides(int c, int r, int[][] dirs, int a, int b) {
		for (int[] d : dirs) {
			int nc = c + d[0];
			int nr = r + d[1];
			while (on(nc, nr)) {
				int piece = board[nr * 8 + nc];
				if (piece != 0) {
					if (piece == a || piece == b) {
						return true;
					}

					break;
				}

				nc += d[0];
				nr += d[1];
			}
		}

		return false;
	}

	int king(boolean white) {
		for (int i = 0; i < 64; i++) {
			if (board[i] == (white ? KING : -KING)) {
				return i;
			}
		}

		return -1;
	}

	boolean inCheck(boolean white) {
		int k = king(white);
		return k >= 0 && attacked(k, !white);
	}

	/** Every legal move for the side to move. */
	List<Move> legalMoves() {
		List<Move> legal = new ArrayList<>();
		for (Move m : pseudoMoves()) {
			ChessRules next = copy();
			next.play(m);
			if (!next.inCheck(whiteToMove)) {
				legal.add(m);
			}
		}

		return legal;
	}

	private List<Move> pseudoMoves() {
		List<Move> moves = new ArrayList<>();
		int sign = whiteToMove ? 1 : -1;
		for (int i = 0; i < 64; i++) {
			int piece = board[i] * sign;
			if (piece <= 0) {
				continue;
			}

			int c = i % 8;
			int r = i / 8;
			switch (piece) {
				case PAWN -> {
					int dr = whiteToMove ? -1 : 1;
					int startRow = whiteToMove ? 6 : 1;
					if (on(c, r + dr) && board[(r + dr) * 8 + c] == 0) {
						moves.add(new Move(i, (r + dr) * 8 + c));
						if (r == startRow && board[(r + 2 * dr) * 8 + c] == 0) {
							moves.add(new Move(i, (r + 2 * dr) * 8 + c));
						}
					}

					for (int dc = -1; dc <= 1; dc += 2) {
						if (on(c + dc, r + dr)) {
							int to = (r + dr) * 8 + c + dc;
							if (board[to] * sign < 0 || to == enPassant) {
								moves.add(new Move(i, to));
							}
						}
					}
				}
				case KNIGHT -> {
					for (int[] j : KNIGHT_JUMPS) {
						addIfFree(moves, i, c + j[0], r + j[1], sign);
					}
				}
				case BISHOP -> slideMoves(moves, i, DIAGONALS, sign);
				case ROOK -> slideMoves(moves, i, STRAIGHTS, sign);
				case QUEEN -> {
					slideMoves(moves, i, DIAGONALS, sign);
					slideMoves(moves, i, STRAIGHTS, sign);
				}
				case KING -> {
					for (int dc = -1; dc <= 1; dc++) {
						for (int dr = -1; dr <= 1; dr++) {
							if (dc != 0 || dr != 0) {
								addIfFree(moves, i, c + dc, r + dr, sign);
							}
						}
					}

					castleMoves(moves, i);
				}
				default -> {
				}
			}
		}

		return moves;
	}

	private void castleMoves(List<Move> moves, int k) {
		boolean white = whiteToMove;
		int home = white ? 60 : 4;
		if (k != home || attacked(home, !white)) {
			return;
		}

		if (castle[white ? 0 : 2] && board[home + 1] == 0 && board[home + 2] == 0 && board[home + 3] == (white ? ROOK : -ROOK)
			&& !attacked(home + 1, !white) && !attacked(home + 2, !white)) {
			moves.add(new Move(home, home + 2));
		}

		if (castle[white ? 1 : 3] && board[home - 1] == 0 && board[home - 2] == 0 && board[home - 3] == 0
			&& board[home - 4] == (white ? ROOK : -ROOK) && !attacked(home - 1, !white) && !attacked(home - 2, !white)) {
			moves.add(new Move(home, home - 2));
		}
	}

	private void addIfFree(List<Move> moves, int from, int c, int r, int sign) {
		if (on(c, r) && board[r * 8 + c] * sign <= 0) {
			moves.add(new Move(from, r * 8 + c));
		}
	}

	private void slideMoves(List<Move> moves, int from, int[][] dirs, int sign) {
		for (int[] d : dirs) {
			int c = from % 8 + d[0];
			int r = from / 8 + d[1];
			while (on(c, r)) {
				int target = board[r * 8 + c] * sign;
				if (target > 0) {
					break;
				}

				moves.add(new Move(from, r * 8 + c));
				if (target < 0) {
					break;
				}

				c += d[0];
				r += d[1];
			}
		}
	}

	/** Plays a move (assumed legal). */
	void play(Move m) {
		int piece = board[m.from()];
		int kind = Math.abs(piece);
		int capturedSquare = m.to();
		if (kind == PAWN && m.to() == enPassant) {
			capturedSquare = m.to() + (piece > 0 ? 8 : -8);
		}

		board[capturedSquare] = 0;
		board[m.to()] = piece;
		board[m.from()] = 0;
		if (kind == PAWN && (m.to() / 8 == 0 || m.to() / 8 == 7)) {
			board[m.to()] = piece > 0 ? QUEEN : -QUEEN;
		}

		if (kind == KING && Math.abs(m.to() - m.from()) == 2) {
			boolean kingSide = m.to() > m.from();
			int rookFrom = kingSide ? m.from() + 3 : m.from() - 4;
			int rookTo = kingSide ? m.from() + 1 : m.from() - 1;
			board[rookTo] = board[rookFrom];
			board[rookFrom] = 0;
		}

		enPassant = kind == PAWN && Math.abs(m.to() - m.from()) == 16 ? (m.to() + m.from()) / 2 : -1;
		for (int sq : new int[] {m.from(), m.to()}) {
			switch (sq) {
				case 60 -> castle[0] = castle[1] = false;
				case 4 -> castle[2] = castle[3] = false;
				case 63 -> castle[0] = false;
				case 56 -> castle[1] = false;
				case 7 -> castle[2] = false;
				case 0 -> castle[3] = false;
				default -> {
				}
			}
		}

		whiteToMove = !whiteToMove;
	}

	// ---- the phone's player ----

	private static final int[] VALUE = {0, 100, 320, 330, 500, 900, 0};

	/** Material, plus a little for central, advanced pieces. Positive is good for white. */
	private int evaluate() {
		int total = 0;
		for (int i = 0; i < 64; i++) {
			int piece = board[i];
			if (piece == 0) {
				continue;
			}

			int kind = Math.abs(piece);
			int c = i % 8;
			int r = i / 8;
			int centre = 6 - (Math.abs(2 * c - 7) + Math.abs(2 * r - 7)) / 2;
			int bonus = kind == KING ? 0 : kind == PAWN ? (piece > 0 ? 6 - r : r - 1) * 4 + centre : centre * 3;
			total += (piece > 0 ? 1 : -1) * (VALUE[kind] + bonus);
		}

		return total;
	}

	/** Searches a few moves ahead and returns the phone's choice, or null if it has no move. */
	Move bestMove(int depth, java.util.Random random) {
		List<Move> moves = legalMoves();
		java.util.Collections.shuffle(moves, random);
		order(moves);
		Move best = null;
		int bestScore = Integer.MIN_VALUE;
		for (Move m : moves) {
			ChessRules next = copy();
			next.play(m);
			int s = -next.search(depth - 1, -1_000_000, 1_000_000);
			if (s > bestScore) {
				bestScore = s;
				best = m;
			}
		}

		return best;
	}

	private int search(int depth, int alpha, int beta) {
		if (depth == 0) {
			return whiteToMove ? evaluate() : -evaluate();
		}

		List<Move> moves = legalMoves();
		if (moves.isEmpty()) {
			return inCheck(whiteToMove) ? -100_000 - depth : 0;
		}

		order(moves);
		for (Move m : moves) {
			ChessRules next = copy();
			next.play(m);
			int s = -next.search(depth - 1, -beta, -alpha);
			if (s >= beta) {
				return beta;
			}

			alpha = Math.max(alpha, s);
		}

		return alpha;
	}

	/** Captures of valuable pieces first, which makes the search much faster. */
	private void order(List<Move> moves) {
		moves.sort((a, b) -> Integer.compare(VALUE[Math.abs(board[b.to()])], VALUE[Math.abs(board[a.to()])]));
	}
}

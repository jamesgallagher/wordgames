package io.github.jamesgallagher.wordgames.domain

/** Who is playing on this install (D35): a random id and the name typed on first open. */
data class PlayerIdentity(val id: String, val name: String)

/** Today's Family Leaderboard (D35), best first. */
data class Leaderboard(
    val date: String,
    val title: String,
    val entries: List<LeaderboardEntry>,
)

/** One finished game: ranked by stars, then by solve time; losses come last. */
data class LeaderboardEntry(
    val rank: Int,
    val name: String,
    val stars: Int,
    val solved: Boolean,
    val seconds: Int,
    /** This install's own row. */
    val isYou: Boolean,
    /**
     * The Sudoku difficulty this entry was played on (S2 server, A4: one board
     * tagged easy/medium/hard); null for every non-Sudoku row, so the board
     * renders a tag only when it is present.
     */
    val difficulty: String? = null,
)

/** "4:05" — minutes and seconds; hours only when a game ran that long ("1:02:03"). */
fun formatPlayTime(totalSeconds: Long): String {
    val seconds = totalSeconds.coerceAtLeast(0)
    val h = seconds / 3600
    val m = (seconds % 3600) / 60
    val s = seconds % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
}

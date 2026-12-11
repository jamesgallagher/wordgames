package io.github.jamesgallagher.wordgames.testing

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source-scanning guard for the test-determinism discipline (W4+W5, step 3).
 *
 * The cross-class "Dispatchers.Main is used concurrently with setting it" race
 * was fixed by confining the main-dispatcher seam to [MainDispatcherRule] and
 * replacing every blocking wait in the ViewModel tests with the rule's test
 * dispatcher. This guard keeps that discipline from creeping back by scanning
 * the unit-test source tree at test time:
 *
 *  1. Setting the main dispatcher (or reaching for the unconfined test
 *     dispatcher to do it) is allowed in [MainDispatcherRule] and nowhere else.
 *  2. The converted ViewModel test classes (the files that instantiate the
 *     rule) never block the thread with a sleep — time is driven by the rule's
 *     dispatcher instead.
 *
 * The guard locates the source root from the runner's working directory (Gradle
 * runs unit tests with the module directory, android/app, as cwd) and FAILS
 * LOUDLY if it cannot find the root or if it finds an implausibly small number
 * of Kotlin sources — it must never pass trivially by scanning nothing.
 *
 * Note for editors of this file: the forbidden symbols are assembled from
 * fragments below so this guard never contains them as contiguous text — the
 * scan covers every Kotlin file in the tree except MainDispatcherRule.kt,
 * including this one.
 */
class TestDeterminismGuardTest {

    @Test
    fun `the unit test source root is found and populated`() {
        val root = locateTestSourceRoot()
        assertTrue("Test source root $root is not a directory", root.isDirectory)
        val files = scanSourceFiles(root)
        assertTrue(
            "MainDispatcherRule.kt is not under $root — the locator found the wrong tree",
            files.any { it.name == RULE_FILE_NAME },
        )
    }

    @Test
    fun `the main dispatcher is only ever set inside the rule file`() {
        val root = locateTestSourceRoot()
        val offenders = mutableListOf<String>()
        for (file in scanSourceFiles(root)) {
            if (file.name == RULE_FILE_NAME) continue // the rule owns the dispatcher lifecycle
            file.readLines().forEachIndexed { index, line ->
                if (SET_MAIN.containsMatchIn(line) || UNCONFINED_MAIN.containsMatchIn(line)) {
                    offenders += "${relativeTo(root, file)}:${index + 1}: ${line.trim()}"
                }
            }
        }
        assertTrue(
            "Setting the main dispatcher outside MainDispatcherRule.kt re-opens the " +
                "cross-class Dispatchers.Main reset race (W4+W5 determinism fix). " +
                "Use the rule instead. Offending line(s):\n${offenders.joinToString("\n")}",
            offenders.isEmpty(),
        )
    }

    @Test
    fun `viewmodel tests never block the thread with a sleep`() {
        val root = locateTestSourceRoot()
        val viewModelTests = scanSourceFiles(root).filter { file ->
            file.name != RULE_FILE_NAME && RULE_INSTANTIATION.containsMatchIn(file.readText())
        }
        // Scope proof: the check must cover the converted classes named in the card.
        val identified = viewModelTests.mapTo(mutableSetOf()) { it.name }
        for (named in CONVERTED_CLASS_NAMES) {
            assertTrue(
                "$named no longer registers as a MainDispatcherRule class — the guard's " +
                    "identification has drifted; fix the identification, not the test.",
                named in identified,
            )
        }
        assertTrue(
            "Expected at least 9 converted ViewModel test classes to be identified, " +
                "found ${viewModelTests.size}",
            viewModelTests.size >= 9,
        )
        val offenders = mutableListOf<String>()
        for (file in viewModelTests) {
            file.readLines().forEachIndexed { index, line ->
                if (SLEEP_CALL.containsMatchIn(line)) {
                    offenders += "${relativeTo(root, file)}:${index + 1}: ${line.trim()}"
                }
            }
        }
        assertTrue(
            "A blocking sleep in a ViewModel test re-opens the timing flake the rule " +
                "removed (W4+W5 determinism fix). Drive time with the rule's dispatcher " +
                "instead. Offending line(s):\n${offenders.joinToString("\n")}",
            offenders.isEmpty(),
        )
    }

    private companion object {
        private const val RULE_FILE_NAME = "MainDispatcherRule.kt"

        /** The tree holds ~48 Kotlin test sources; the floor catches a broken locator. */
        private const val MIN_SOURCE_FILES = 30

        /** The two converted classes named in the card — the scope-proof anchors. */
        private val CONVERTED_CLASS_NAMES =
            setOf("LeaderboardGameKeyingTest.kt", "UpdateGameplayDeferralTest.kt")

        // Assembled from fragments: this file is scanned too, so it must never
        // contain the forbidden symbols as contiguous text.
        private val SET_MAIN = Regex("\\bset" + "Main\\b")
        private val UNCONFINED_MAIN = Regex("\\bUnconfined" + "TestDispatcher\\b")
        private val RULE_INSTANTIATION = Regex("MainDispatcher" + "Rule\\s*\\(")
        private val SLEEP_CALL = Regex("Thread" + "\\.sleep\\s*\\(")
    }

    /**
     * Resolves the unit-test source root. Gradle runs unit tests with the module
     * directory (android/app) as the working directory; the fallbacks cover a
     * runner that starts elsewhere (e.g. the repo root). Throws rather than
     * returning a plausible-but-wrong directory.
     */
    private fun locateTestSourceRoot(): File {
        val workingDir = System.getProperty("user.dir")
            ?: throw AssertionError("user.dir is not set — cannot locate the test source root")
        val userDir = File(workingDir)
        val bases = mutableListOf(userDir)
        var parent = userDir.parentFile
        var hops = 0
        while (parent != null && hops < 6) {
            bases += parent
            parent = parent.parentFile
            hops++
        }
        val relativeRoots = listOf("src/test/java", "android/app/src/test/java")
        for (base in bases) {
            for (relative in relativeRoots) {
                val candidate = base.resolve(relative)
                if (candidate.isDirectory) return candidate
            }
        }
        throw AssertionError(
            "Could not locate the unit-test source root: looked for " +
                relativeRoots.joinToString(" or ") + " under " +
                bases.joinToString { it.path } +
                ". Gradle runs unit tests with the module directory (android/app) as " +
                "the working directory; if that changed, update this guard's locator. " +
                "Refusing to pass by scanning nothing.",
        )
    }

    private fun scanSourceFiles(root: File): List<File> {
        val files = root.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
        assertTrue(
            "Found ${files.size} Kotlin test sources under $root; expected at least " +
                "$MIN_SOURCE_FILES. The guard would pass trivially by scanning nothing — " +
                "refusing.",
            files.size >= MIN_SOURCE_FILES,
        )
        return files
    }

    private fun relativeTo(root: File, file: File): String =
        root.toPath().relativize(file.toPath()).toString().replace('\\', '/')
}

package com.rsstowhisper

import org.slf4j.LoggerFactory
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.text.Normalizer
import java.util.UUID
import kotlin.math.pow

private val logger = LoggerFactory.getLogger("com.rsstowhisper.Utils")

private val CONSECUTIVE_DASHES = Regex("-{2,}")
private val COMBINING_MARKS = Regex("\\p{M}+")

/**
 * ASCII only: a feed sends `ú` composed or as `u` + a combining mark, and a byte-exact volume
 * holds the two spellings apart. ASCII has no normalisation forms, so a slug has one spelling.
 */
fun escapeFilename(filename: String?): String {
    if (filename.isNullOrEmpty()) return ""

    val escaped =
        Normalizer
            .normalize(filename, Normalizer.Form.NFKD)
            .replace(COMBINING_MARKS, "")
            .map { if (it.isLetterOrDigit() && it.code < 128) it else '-' }
            .joinToString("")
            .replace(CONSECUTIVE_DASHES, "-")

    return if (escaped.endsWith("-")) escaped.dropLast(1) else escaped
}

fun timeToSeconds(timeStr: String?): Int {
    if (timeStr.isNullOrBlank()) return 0

    return try {
        val parts = timeStr.split(":")
        parts
            .reversed()
            .mapIndexed { place, part ->
                val value = part.toDoubleOrNull() ?: 0.0
                value * 60.0.pow(place)
            }.sum()
            .toInt()
    } catch (_: Exception) {
        logger.error("Couldn't parse $timeStr into seconds")
        0
    }
}

/** Where [createPath] would put it, without creating anything. */
fun resolvePath(
    parentPath: Path,
    directoryName: String,
): Path {
    val escaped = escapeFilename(directoryName)
    require(escaped.isNotEmpty()) { "$directoryName has no ASCII letters or digits to name a directory" }
    return findCaseInsensitive(parentPath, escaped) ?: parentPath.resolve(escaped)
}

fun createPath(
    parentPath: Path,
    directoryName: String,
): Path = resolvePath(parentPath, directoryName).also { Files.createDirectories(it) }

/**
 * `escapeFilename` preserves case, so re-capitalising a podcast's name in
 * `pods.yaml` used to produce a SECOND directory for the same show. It
 * happened: one feed shipped as both `HBR-Ideacast` (635 episodes) and
 * `HBR-IdeaCast` (34). Downstream, train/test splits group on the first path
 * component, so one show sat on both sides of the split boundary and leaked
 * its hosts, jingles and recurring sponsors across it.
 *
 * Reusing the existing directory rather than case-folding the stored name:
 * 17,750 directories exist, and renaming them is a migration in its own right.
 * The defect is that a second directory can appear, not that the first has
 * capitals. An accented directory from before accents were stripped matches the same way.
 */
private fun findCaseInsensitive(
    parentPath: Path,
    name: String,
): Path? {
    if (!Files.isDirectory(parentPath)) return null
    val matches =
        parentPath
            .toFile()
            .listFiles()
            ?.filter { it.isDirectory && escapeFilename(it.name).equals(name, ignoreCase = true) }
            ?.sortedBy { it.name }
            .orEmpty()
    if (matches.isEmpty()) return null
    // listFiles() has no order, so an exact name must win or a half-migrated show splits.
    val match = matches.firstOrNull { it.name == name } ?: matches.first()
    if (matches.size > 1) {
        logger.error("${matches.map { it.name }} all name $name; using ${match.name}. Merge them.")
    } else if (match.name != name) {
        logger.info("Reusing existing directory ${match.name} for $name (differs only by case or accents)")
    }
    return match.toPath()
}

/** A reader of [target] sees the old file or the new one, never part of one. */
fun writeWhole(
    target: Path,
    content: String,
) = writeWhole(target, content.toByteArray())

fun writeWhole(
    target: Path,
    content: ByteArray,
) {
    // Not createTempFile, whose files only their owner can read: other machines read these over a share.
    val staged = target.resolveSibling(".${target.fileName}.${UUID.randomUUID()}.new")
    try {
        Files.write(staged, content)
        moveOver(staged, target)
    } finally {
        Files.deleteIfExists(staged)
    }
}

fun moveOver(
    staged: Path,
    target: Path,
) {
    try {
        Files.move(staged, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    } catch (_: AtomicMoveNotSupportedException) {
        // Some network volumes refuse an atomic move. A plain replace is still better than a partial write.
        Files.move(staged, target, StandardCopyOption.REPLACE_EXISTING)
    }
}

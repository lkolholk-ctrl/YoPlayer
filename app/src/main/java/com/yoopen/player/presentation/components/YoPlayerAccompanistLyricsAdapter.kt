package com.yoopen.player.presentation.components

import com.mocharealm.accompanist.lyrics.core.model.ISyncedLine
import com.mocharealm.accompanist.lyrics.core.model.SyncedLyrics
import com.mocharealm.accompanist.lyrics.core.model.karaoke.KaraokeAlignment
import com.mocharealm.accompanist.lyrics.core.model.karaoke.KaraokeLine
import com.mocharealm.accompanist.lyrics.core.model.karaoke.KaraokeSyllable
import com.mocharealm.accompanist.lyrics.core.model.synced.SyncedLine as AccompanistSyncedLine
import com.yoopen.player.data.model.SyncedLine
import com.yoopen.player.data.model.SyncedWord

internal data class AccompanistConvertedLyrics(
    val syncedLyrics: SyncedLyrics,
    val lineMapping: Map<ISyncedLine, SyncedLine>,
)

internal object YoPlayerAccompanistLyricsAdapter {

    fun convert(
        lines: List<SyncedLine>,
        duetLayoutEnabled: Boolean = true,
        showBackgroundVocals: Boolean = true,
    ): AccompanistConvertedLyrics {
        if (lines.isEmpty()) {
            return AccompanistConvertedLyrics(
                syncedLyrics = SyncedLyrics(lines = emptyList()),
                lineMapping = emptyMap(),
            )
        }

        val sorted = lines
            .filter {
                it.line.isNotBlank() ||
                    (showBackgroundVocals && it.background?.text?.isNotBlank() == true)
            }
            .sortedBy { it.time }

        if (sorted.isEmpty()) {
            return AccompanistConvertedLyrics(
                syncedLyrics = SyncedLyrics(lines = emptyList()),
                lineMapping = emptyMap(),
            )
        }

        val primaryVoice = sorted.firstNotNullOfOrNull { it.voice }
        val mapping = IdentityHashMapOrWrap(sorted.size)
        val resultLines = ArrayList<ISyncedLine>(sorted.size)

        sorted.forEachIndexed { index, sourceLine ->
            val start = sourceLine.time.coerceAtLeast(0)
            val nextStart = sorted.drop(index + 1).firstOrNull { it.time > sourceLine.time }?.time
            val lastWordEnd = sourceLine.words?.lastOrNull()?.let { w ->
                w.endTime?.takeIf { it > sourceLine.time } ?: w.time.takeIf { it > sourceLine.time }
            }
            val bgEnd = if (showBackgroundVocals) {
                sourceLine.background?.words?.lastOrNull()?.let { w ->
                    w.endTime?.takeIf { it > sourceLine.time } ?: w.time.takeIf { it > sourceLine.time }
                }
            } else null

            val rawEnd = when {
                nextStart != null -> nextStart
                lastWordEnd != null -> lastWordEnd + 400
                bgEnd != null -> bgEnd + 400
                else -> start + 4000
            }
            val end = rawEnd.coerceAtLeast(start + 1)

            val alignment = if (
                duetLayoutEnabled &&
                sourceLine.voice != null &&
                primaryVoice != null &&
                sourceLine.voice != primaryVoice
            ) {
                KaraokeAlignment.End
            } else {
                KaraokeAlignment.Start
            }

            val sanitizedWords = sourceLine.words
                ?.let(::sanitizeSyncedWords)
                ?.takeIf { it.isNotEmpty() }

            val bg = if (showBackgroundVocals) sourceLine.background else null
            val accompanimentLines = if (bg != null && bg.text.isNotBlank()) {
                val bgWords = bg.words?.let(::sanitizeSyncedWords)?.takeIf { it.isNotEmpty() }
                val bgStart = bgWords?.firstOrNull()?.time?.coerceAtLeast(0) ?: start
                val bgLastEnd = bgWords?.lastOrNull()?.let { it.endTime ?: it.time }
                val bgLineEnd = (bgLastEnd?.takeIf { it > bgStart } ?: end).coerceAtLeast(bgStart + 1)
                val bgSyllables = if (bgWords != null) {
                    buildSyllables(bgWords, bgStart, bgLineEnd)
                } else {
                    listOf(KaraokeSyllable(content = sanitizeLyricLineText(bg.text), start = bgStart, end = bgLineEnd))
                }
                listOf(
                    KaraokeLine.AccompanimentKaraokeLine(
                        syllables = bgSyllables,
                        translation = null,
                        alignment = alignment,
                        start = bgStart,
                        end = bgLineEnd,
                        phonetic = null,
                        hasSubLineTiming = bgWords != null,
                    )
                )
            } else {
                null
            }

            val lineText = sanitizeLyricLineText(sourceLine.line)
            val translation = sourceLine.translation?.takeIf { it.isNotBlank() }
            val phonetic = sourceLine.romanization?.takeIf { it.isNotBlank() }

            val converted: ISyncedLine = if (
                sanitizedWords == null &&
                accompanimentLines == null &&
                alignment == KaraokeAlignment.Start &&
                phonetic == null
            ) {
                AccompanistSyncedLine(
                    content = lineText,
                    translation = translation,
                    start = start,
                    end = end,
                )
            } else {
                val syllables = if (sanitizedWords != null) {
                    buildSyllables(sanitizedWords, start, end)
                } else {
                    listOf(KaraokeSyllable(content = lineText, start = start, end = end))
                }
                KaraokeLine.MainKaraokeLine(
                    syllables = syllables,
                    translation = translation,
                    alignment = alignment,
                    start = start,
                    end = end,
                    phonetic = phonetic,
                    accompanimentLines = accompanimentLines,
                    hasSubLineTiming = sanitizedWords != null,
                )
            }

            resultLines.add(converted)
            mapping[converted] = sourceLine
        }

        return AccompanistConvertedLyrics(
            syncedLyrics = SyncedLyrics(lines = resultLines),
            lineMapping = mapping,
        )
    }

    private fun buildSyllables(
        words: List<SyncedWord>,
        lineStart: Int,
        lineEnd: Int,
    ): List<KaraokeSyllable> {
        val result = ArrayList<KaraokeSyllable>(words.size)
        words.forEachIndexed { index, word ->
            val wordStart = word.time.coerceAtLeast(lineStart)
            val nextStart = words.getOrNull(index + 1)?.time
            val wordEnd = (word.endTime?.takeIf { it > wordStart }
                ?: nextStart?.takeIf { it > wordStart }
                ?: lineEnd)
                .coerceAtLeast(wordStart + 1)

            val content = if (index > 0 && word.startsNewWord) {
                " ${word.word}"
            } else {
                word.word
            }
            result.add(
                KaraokeSyllable(
                    content = content,
                    start = wordStart,
                    end = wordEnd,
                )
            )
        }
        return result
    }

    @Suppress("FunctionName")
    private fun IdentityHashMapOrWrap(capacity: Int): MutableMap<ISyncedLine, SyncedLine> =
        java.util.IdentityHashMap(capacity)
}

/*
 * Copyright (c) 2026 HChenX
 *
 * Licensed under the MIT License. See LICENSE in the project root for details.
 *
 * SPDX-License-Identifier: MIT
 */

package com.yz.slx.saltplayer

import com.hchen.superlyricx.plugin.api.AppHookContext
import com.hchen.superlyricx.plugin.api.AppHookPlugin
import com.hchen.superlyricx.plugin.api.CoreFetchQuery
import com.hchen.superlyricx.plugin.api.CoreFetchResult
import com.hchen.superlyricx.plugin.api.LyricFormatHint
import com.hchen.superlyricx.plugin.api.PluginLyricDoc
import com.hchen.superlyricx.plugin.api.SubmitOptions
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * SuperLyricX [AppHookPlugin] for Salt Player (`com.salt.music`).
 *
 * Ported from SuperLyric's Salt provider:
 * - On every Salt track change (current-song StateFlow write, plus Salt's gated `Song`
 *   callback as an early hint) the core is held briefly while the host's own lyric document is
 *   awaited.
 * - On lyric setup (`(LyricsDocument, String)`) the raw `sourceText` is parsed with the host
 *   parser and submitted with the real `Song` metadata, not Salt's polluted `MediaMetadata`.
 * - The `Song` metadata is never guessed from a previous track: it comes from the cache filled
 *   by the current track's own callbacks, or is read from Salt's current-song StateFlow. If it
 *   still cannot be resolved the metadata is left blank so the parser uses the lyric's own
 *   `[ti:]/[ar:]` tags.
 * - When the lyric is missing or unparseable, the track is released back to SuperLyricX core
 *   (online lookup) with a clean [com.hchen.superlyricx.plugin.api.TrackOverride] when enabled.
 */
class SaltPlayerAppHookPlugin : AppHookPlugin {

    private val installed = AtomicBoolean(false)
    private val eventSeq = AtomicLong(0L)
    private val worker: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "SLX-SaltPlayerHook").apply { isDaemon = true }
    }

    private val songs = ConcurrentHashMap<String, SaltSongMeta>()

    @Volatile
    private var lastNotifiedSongId: String? = null

    @Volatile
    private var lastLyricKey: String? = null

    @Volatile
    private var anchorsRef: SaltAnchors? = null

    override fun onHookPackage(context: AppHookContext) {
        if (context.processName != context.packageName) {
            context.logger.d("Skipping auxiliary process ${context.processName}")
            return
        }
        if (!installed.compareAndSet(false, true)) {
            context.logger.d("SaltPlayerAppHookPlugin already installed in ${context.processName}")
            return
        }

        context.logger.i(
            "Initializing SaltPlayerAppHookPlugin on SuperLyricX host v${context.hostVersionCode}",
        )

        val anchors = SaltAnchors(context, object : SaltAnchors.Listener {
            override fun onSong(song: SaltSongMeta) {
                handleSong(context, song)
            }

            override fun onLyrics(sourceText: String, songId: String) {
                handleLyrics(context, sourceText, songId)
            }
        })
        anchorsRef = anchors
        if (!anchors.install()) {
            // Do not keep core held when this plugin cannot hook the host.
            setAutoHoldPolicy(context, enabled = false)
            context.logger.w("Salt anchors not installed; SuperLyricX core will handle lyrics")
            return
        }
        syncAutoHoldPolicy(context)
    }

    private fun syncAutoHoldPolicy(context: AppHookContext) {
        setAutoHoldPolicy(context, enabled = true)
    }

    private fun setAutoHoldPolicy(context: AppHookContext, enabled: Boolean) {
        val applied = runCatching {
            context.bridge.setAutoHoldPolicy(
                context.packageName,
                enabled,
                SaltPlayerSettings.holdTimeoutMs(context.config),
                SaltPlayerSettings.timeoutPolicy(context.config),
            )
        }.onFailure { context.logger.w("setAutoHoldPolicy failed", it) }.getOrDefault(false)
        context.logger.d("setAutoHoldPolicy enabled=$enabled returned $applied")
    }

    @Synchronized
    private fun handleSong(context: AppHookContext, song: SaltSongMeta) {
        if (song.songId.isBlank()) return
        if (songs.size >= MAX_CACHED_SONGS) songs.clear()
        songs[song.songId] = song

        // The current-song StateFlow can report the same song more than once (setValue chaining
        // into compare-and-set, same-song metadata refresh, or both the flow hook and Salt's
        // early Song callback). Only the first report for a track should hold the core.
        if (lastNotifiedSongId == song.songId) return
        lastNotifiedSongId = song.songId
        eventSeq.incrementAndGet()

        syncAutoHoldPolicy(context)
        val timeoutMs = SaltPlayerSettings.holdTimeoutMs(context.config)
        context.logger.d(
            "Track changed: id=${song.songId} title=\"${song.title}\" artist=\"${song.artist}\"; " +
                "holding core for ${timeoutMs}ms",
        )
        val held = runCatching {
            context.bridge.holdTrack(
                packageName = context.packageName,
                timeoutMs = timeoutMs,
                timeoutPolicy = SaltPlayerSettings.timeoutPolicy(context.config),
            )
        }.onFailure { context.logger.w("holdTrack failed", it) }.getOrDefault(false)
        if (!held) context.logger.d("holdTrack rejected for ${song.songId}")
    }

    private fun resolveMetadata(
        sourceText: String,
        songId: String,
        meta: SaltSongMeta?,
    ): SaltSongMeta {
        val hostTitle = SaltMetadataSanitizer.cleanTitle(meta?.title)
        val hostArtist = SaltMetadataSanitizer.clean(meta?.artist)
        val hostAlbum = SaltMetadataSanitizer.clean(meta?.album)
        val artist = hostArtist.ifEmpty { SaltLyricFallback.artistFromLyrics(sourceText) }
        val title = hostTitle.ifEmpty { SaltLyricFallback.titleFromLyrics(sourceText, artist) }
        return SaltSongMeta(
            songId = meta?.songId ?: songId,
            title = title,
            artist = artist,
            album = hostAlbum,
            durationMs = meta?.durationMs ?: 0L,
        )
    }

    private fun handleLyrics(
        context: AppHookContext,
        sourceText: String,
        songId: String,
    ) {
        val key = "$songId\u0000$sourceText"
        if (key == lastLyricKey) return
        lastLyricKey = key

        var meta = songs[songId]
        if (meta == null) {
            // Salt's early Song callback is gated internally and can be dropped; read the
            // host's own current-song StateFlow instead. Only accept it when it carries the
            // same track id as the lyric document, so a late lyric can never attach the
            // previous track's metadata.
            val hostSong = anchorsRef?.currentSong()
            if (hostSong != null && hostSong.songId == songId) {
                meta = hostSong
                handleSong(context, hostSong)
            }
        }
        // Sanitize host metadata and fill a missing/placeholder title from this lyric document
        // only (never from a previous track or MediaMetadata).
        val resolved = resolveMetadata(sourceText, songId, meta)
        context.logger.d(
            "Lyrics received: songId=$songId len=${sourceText.length} " +
                "title=\"${resolved.title}\" artist=\"${resolved.artist}\" metaResolved=${meta != null}",
        )
        val seq = eventSeq.incrementAndGet()
        worker.execute {
            try {
                if (eventSeq.get() != seq) return@execute
                processLyrics(context, seq, sourceText, resolved)
            } catch (t: Throwable) {
                context.logger.e("Lyric processing failed", t)
            }
        }
    }

    private fun sanitizeDoc(doc: PluginLyricDoc, meta: SaltSongMeta): PluginLyricDoc {
        val title = SaltMetadataSanitizer.cleanTitle(doc.title).ifEmpty { meta.title }
        val artist = SaltMetadataSanitizer.clean(doc.artist).ifEmpty { meta.artist }
        val album = SaltMetadataSanitizer.clean(doc.album).ifEmpty { meta.album }
        if (title == doc.title && artist == doc.artist && album == doc.album) return doc
        return PluginLyricDoc(
            lines = doc.lines,
            title = title,
            artist = artist,
            album = album,
            durationMs = doc.durationMs,
            lyricId = doc.lyricId,
        )
    }

    private fun processLyrics(
        context: AppHookContext,
        seq: Long,
        sourceText: String,
        meta: SaltSongMeta,
    ) {
        val lyricId = meta.songId.takeIf { it.isNotBlank() }?.let { "salt:$it" }
        val parsed = runCatching {
            context.parser.parse(
                rawText = sourceText,
                format = LyricFormatHint.AUTO,
                title = meta.title,
                artist = meta.artist,
                album = meta.album,
                durationMs = meta.durationMs,
                lyricId = lyricId,
            )
        }.onFailure { context.logger.w("Parser failed for songId=${meta.songId}", it) }.getOrNull()
        if (parsed == null || parsed.isEmpty) {
            context.logger.w("Parsed no lines from Salt sourceText (songId=${meta.songId})")
            releaseToCore(context, meta)
            return
        }

        var doc: PluginLyricDoc = sanitizeDoc(parsed, meta)
        if (SaltPlayerSettings.mergeCoreTranslation(context.config)) {
            val hasTranslation = doc.lines.any { !it.translation.isNullOrBlank() }
            if (!hasTranslation && meta.title.isNotBlank()) {
                val coreResult = context.bridge.fetchOnlineLyrics(
                    CoreFetchQuery(
                        title = meta.title,
                        artist = meta.artist,
                        album = meta.album,
                        durationMs = meta.durationMs,
                        preferredCatalog = null,
                    ),
                )
                if (coreResult is CoreFetchResult.Success) {
                    doc = context.parser.mergeTranslation(doc, coreResult.doc)
                    context.logger.d("Merged translation from ${coreResult.providerName}")
                }
            }
        }

        if (eventSeq.get() != seq) return
        submitWithRetry(context, seq, doc, meta, attempt = 0)
    }

    private fun submitWithRetry(
        context: AppHookContext,
        seq: Long,
        doc: PluginLyricDoc,
        meta: SaltSongMeta,
        attempt: Int,
    ) {
        if (eventSeq.get() != seq) return
        // Pass every parameter explicitly: default-argument calls resolve to the synthetic
        // DefaultConstructorMarker constructor, which R8 strips from the host API.
        val options = SubmitOptions(
            offsetMs = 0L,
            enableCoreOffsetCalibration = SaltPlayerSettings.enableCoreCalibration(context.config),
            sourceLabel = "椒盐音乐 Hook",
        )
        val submitted = runCatching {
            context.bridge.submitLyric(context.packageName, doc, options)
        }.onFailure { context.logger.w("submitLyric threw", it) }.getOrDefault(false)
        if (submitted) {
            context.logger.i(
                "Submitted Salt lyric: title=\"${doc.title}\" lines=${doc.lines.size} " +
                    "words=${doc.lines.sumOf { it.words.size }}",
            )
            return
        }
        if (attempt < MAX_SUBMIT_RETRIES) {
            context.logger.d(
                "submitLyric rejected for \"${meta.title}\"; retrying (${attempt + 1}/$MAX_SUBMIT_RETRIES)",
            )
            worker.schedule(
                { submitWithRetry(context, seq, doc, meta, attempt + 1) },
                SUBMIT_RETRY_DELAY_MS,
                TimeUnit.MILLISECONDS,
            )
        } else {
            context.logger.w("submitLyric failed after retries for \"${meta.title}\"; releasing to core")
            releaseToCore(context, meta)
        }
    }

    private fun releaseToCore(context: AppHookContext, meta: SaltSongMeta) {
        if (!SaltPlayerSettings.fallbackToCore(context.config)) return
        context.bridge.releaseToCore(context.packageName, meta.toTrackOverride())
    }

    private companion object {
        const val MAX_CACHED_SONGS = 64
        const val MAX_SUBMIT_RETRIES = 2
        const val SUBMIT_RETRY_DELAY_MS = 450L
    }
}

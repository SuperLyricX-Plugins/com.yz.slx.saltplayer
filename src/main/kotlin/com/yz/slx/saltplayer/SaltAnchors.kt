/*
 * Copyright (c) 2026 HChenX
 *
 * Licensed under the MIT License. See LICENSE in the project root for details.
 *
 * SPDX-License-Identifier: MIT
 */

package com.yz.slx.saltplayer

import com.hchen.hooktool.kt.argOrNull
import com.hchen.hooktool.kt.hook
import com.hchen.hooktool.kt.thisAs
import com.hchen.hooktool.reflect.Reflect
import com.hchen.superlyricx.plugin.api.AppHookContext
import com.hchen.superlyricx.plugin.api.TrackOverride
import org.luckypray.dexkit.query.FindClass
import org.luckypray.dexkit.query.matchers.ClassMatcher
import java.io.File
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/**
 * Cleans `Song`/lyric metadata before it is submitted to SuperLyricX.
 *
 * Salt's ID3 reader can leave a leading U+FEFF on text frames whose tags carry a doubled BOM
 * (e.g. `TIT2 = 01 FF FE FF FE ...`), and lyric documents may carry placeholder title tags such
 * as `[ti:？]`. Kotlin's `trim()` does not strip U+FEFF, so a raw value would either keep the
 * invisible marker or be discarded as unusable and fall back to the lyric's `？` placeholder.
 */
internal object SaltMetadataSanitizer {
    fun clean(raw: String?): String {
        if (raw.isNullOrEmpty()) return ""
        val stripped = buildString(raw.length) {
            for (ch in raw) {
                if (!isInvisible(ch)) append(ch)
            }
        }
        return stripped.trim()
    }

    /** Same as [clean], plus turns blank or `?`/`？`-only placeholder values into `""`. */
    fun cleanTitle(raw: String?): String {
        val cleaned = clean(raw)
        if (cleaned.isEmpty()) return ""
        if (cleaned.all { it == '?' || it == '？' || it.isWhitespace() }) return ""
        return cleaned
    }

    private fun isInvisible(ch: Char): Boolean =
        ch == '\uFEFF' || ch == '\uFFFE' ||
            ch == '\u200B' || ch == '\u200C' || ch == '\u200D' ||
            ch == '\u2060' || ch == '\u00AD' ||
            ch.isISOControl()
}

/**
 * Derives missing metadata from the current track's own lyric document only.
 * Never reads another track or the host's polluted `MediaMetadata`.
 */
internal object SaltLyricFallback {
    private val leadTag = Regex("""^\[(ti|ar|al):(.*)]$""", RegexOption.IGNORE_CASE)
    private val leadTimestamp = Regex("""^(?:\s*\[\d{1,4}:\d{1,3}(?:[.:]\d{1,3})?])+\s*""")
    private val creditSeparator = Regex("""\s+[-–—]\s+""")
    private val artistTokenSplitter = Regex("""[\s/、,，&＆;；+×]+""")

    fun titleFromLyrics(sourceText: String, artist: String): String {
        var tagTitle = ""
        var firstLine = ""
        for (rawLine in sourceText.lineSequence()) {
            val line = SaltMetadataSanitizer.clean(rawLine)
            if (line.isEmpty()) continue
            val tag = leadTag.matchEntire(line)
            if (tag != null) {
                if (tag.groupValues[1].equals("ti", ignoreCase = true) && tagTitle.isEmpty()) {
                    tagTitle = SaltMetadataSanitizer.cleanTitle(tag.groupValues[2])
                }
                continue
            }
            if (firstLine.isEmpty()) {
                // Skip bracketed metadata lines such as `[by:...]` or `[offset:...]`.
                if (line.startsWith("[") && !leadTimestamp.containsMatchIn(line)) continue
                firstLine = SaltMetadataSanitizer.cleanTitle(line.replaceFirst(leadTimestamp, ""))
            }
        }
        if (tagTitle.isNotEmpty()) return tagTitle
        return titleFromCreditLine(firstLine, artist)
    }

    fun artistFromLyrics(sourceText: String): String {
        for (rawLine in sourceText.lineSequence()) {
            val tag = leadTag.matchEntire(SaltMetadataSanitizer.clean(rawLine)) ?: continue
            if (tag.groupValues[1].equals("ar", ignoreCase = true)) {
                val artist = SaltMetadataSanitizer.cleanTitle(tag.groupValues[2])
                if (artist.isNotEmpty()) return artist
            }
        }
        return ""
    }

    private fun titleFromCreditLine(line: String, artist: String): String {
        if (line.isEmpty()) return ""
        val separators = creditSeparator.findAll(line).toList()
        if (separators.isEmpty()) return ""
        // Prefer the rightmost credit so a title containing " - " keeps its full text.
        val last = separators.last()
        if (artistMatches(SaltMetadataSanitizer.cleanTitle(line.substring(last.range.last + 1)), artist)) {
            return SaltMetadataSanitizer.cleanTitle(line.substring(0, last.range.first))
        }
        // Then the leftmost credit for artist-first files such as "artist - title - extra".
        val first = separators.first()
        if (artistMatches(SaltMetadataSanitizer.cleanTitle(line.substring(0, first.range.first)), artist)) {
            return SaltMetadataSanitizer.cleanTitle(line.substring(first.range.last + 1))
        }
        // Without a matching known artist the order cannot be determined; do not guess.
        return ""
    }

    private fun artistMatches(value: String, artist: String): Boolean {
        if (value.isEmpty() || artist.isEmpty()) return false
        if (value.equals(artist, ignoreCase = true)) return true
        val valueTokens = value.lowercase().split(artistTokenSplitter).filterTo(HashSet()) { it.isNotEmpty() }
        val artistTokens = artist.lowercase().split(artistTokenSplitter).filterTo(HashSet()) { it.isNotEmpty() }
        return valueTokens.any { it in artistTokens }
    }
}

/**
 * Real track fields from Salt's own `com.salt.music.data.entry.Song`.
 *
 * Salt overwrites `MediaMetadata` title/artist with lyric lines once Bluetooth lyrics are on,
 * so the host metadata cannot be trusted for identity or core fallback.
 */
internal data class SaltSongMeta(
    val songId: String,
    val title: String,
    val artist: String,
    val album: String,
    val durationMs: Long,
) {
    fun toTrackOverride(): TrackOverride? {
        val cleanTitle = SaltMetadataSanitizer.cleanTitle(title).takeIf { it.isNotEmpty() }
        val cleanArtist = SaltMetadataSanitizer.clean(artist).takeIf { it.isNotEmpty() }
        val cleanAlbum = SaltMetadataSanitizer.clean(album).takeIf { it.isNotEmpty() }
        val cleanDuration = durationMs.takeIf { it > 0L }
        if (cleanTitle == null && cleanArtist == null && cleanAlbum == null && cleanDuration == null) {
            return null
        }
        return TrackOverride(
            title = cleanTitle,
            artist = cleanArtist,
            album = cleanAlbum,
            durationMs = cleanDuration,
        )
    }
}

/**
 * Salt Player (`com.salt.music`) hook anchors, ported from SuperLyric's `SaltAnchors`.
 *
 * Hooks three entry points:
 * - `(LyricsDocument, String) void` on `MusicController`: reads the raw `sourceText` field of
 *   the document, which is the host's untouched lyric text (before verbatim token trimming).
 * - `static void (..., Song, long, long, Long, ...)` on `MusicController`: the host's
 *   "song changed" coalesce handler. It captures real title/artist/album/duration, but it is
 *   gated by Salt's internal ready/transition flags and can silently drop calls, so it is only
 *   an early notification.
 * - The write methods of Salt's own current-song `MutableStateFlow` (`MusicController` holds a
 *   static `StateFlow<Song?>`): Salt updates that flow on every actual track change (new song
 *   starts in the audio pipeline, or same-song metadata refresh) and it is the state the rest of
 *   the app reads. Hooking its setter/compare-and-set gives an authoritative, un-gated signal.
 *
 * All obfuscated names are resolved structurally at runtime; the flow object is located by
 * reading each candidate static StateFlow and checking whether its value is a `Song`.
 *
 * `LyricsDocument` may be obfuscated, so it is located through DexKit using its `toString`
 * anchor `LyricsDocument(sourceText=`.
 */
internal class SaltAnchors(
    private val context: AppHookContext,
    private val listener: Listener,
) {
    interface Listener {
        fun onSong(song: SaltSongMeta)
        fun onLyrics(sourceText: String, songId: String)
    }

    private val logger = context.logger
    private val anchors = this

    @Volatile
    private var sourceField: Field? = null

    /** The app's `MutableStateFlow<Song?>` holding the current track (obfuscated type). */
    @Volatile
    private var songFlow: Any? = null

    @Volatile
    private var songFlowHooked = false

    @Volatile
    private var songClass: Class<*>? = null

    private val songFlowLock = Any()

    fun install(): Boolean {
        val documentClass = locateDocumentClass() ?: return false

        val stringFields = collectStringFields(documentClass)
        if (stringFields.isEmpty()) {
            logger.w("No String field found on ${documentClass.name}")
            return false
        }
        sourceField = findSourceTextField(stringFields)

        val controllerClass = loadClass(CONTROLLER_CLASS)
        if (controllerClass == null) {
            logger.w("$CONTROLLER_CLASS not found")
            return false
        }

        if (!installLyricEntryHook(controllerClass, documentClass)) {
            logger.w("No matching lyric entry method on MusicController")
            return false
        }

        installSongProbe(controllerClass)
        return true
    }

    /**
     * Reads the host's current `Song` straight from Salt's current-song StateFlow.
     *
     * Safe to call from any thread and at any time; returns null until the flow is resolved
     * (it can only be identified once it holds a `Song`, i.e. after the first track is set).
     */
    fun currentSong(): SaltSongMeta? {
        val flow = songFlow ?: resolveSongFlow() ?: return null
        val value = readFlowValue(flow) ?: return null
        if (!isSongInstance(value)) return null
        return toMeta(value)
    }

    private fun locateDocumentClass(): Class<*>? {
        val apkPath = context.applicationInfo.sourceDir
        if (apkPath.isNullOrBlank()) {
            logger.w("ApplicationInfo.sourceDir is blank")
            return null
        }

        val cache = context.dexKit.cacheFor(context.packageName, apkFingerprint(apkPath))
        cache.getString(DOCUMENT_CACHE_KEY)?.takeIf { it.isNotBlank() }?.let { cached ->
            loadClass(cached)?.let {
                logger.d("DexKit cache hit: $cached")
                return it
            }
            cache.remove(DOCUMENT_CACHE_KEY)
        }

        if (!context.dexKit.isAvailable()) {
            logger.w("DexKit native library unavailable in ${context.packageName}")
            return null
        }

        return runCatching {
            context.dexKit.open(apkPath).use { bridge ->
                val classes = bridge.findClass(
                    FindClass.create().matcher(
                        ClassMatcher.create().usingEqStrings(DOCUMENT_ANCHOR),
                    ),
                )
                val chosen = classes.singleOrNull()
                if (chosen == null) {
                    logger.w("DexKit could not uniquely match anchor \"$DOCUMENT_ANCHOR\"")
                    return@use null
                }
                cache.putString(DOCUMENT_CACHE_KEY, chosen.name)
                logger.i("DexKit resolved LyricsDocument -> ${chosen.name} (cached)")
                loadClass(chosen.name)
            }
        }.onFailure { err ->
            logger.e("DexKit lookup failed for \"$DOCUMENT_ANCHOR\"", err)
        }.getOrNull()
    }

    private fun installLyricEntryHook(controllerClass: Class<*>, documentClass: Class<*>): Boolean {
        val target = controllerClass.declaredMethods.firstOrNull { method ->
            val params = method.parameterTypes
            params.size == 2 &&
                params[0] == documentClass &&
                params[1] == String::class.java &&
                method.returnType == Void.TYPE
        } ?: return false

        target.isAccessible = true
        hook(target) {
            after {
                val document = argOrNull<Any>(0) ?: return@after
                val field = anchors.sourceField ?: anchors.matchSourceTextField(document)?.also {
                    anchors.sourceField = it
                    anchors.logger.i("Resolved sourceText field via toString anchor: ${it.name}")
                } ?: return@after
                val sourceText = (field.get(document) as? String)?.trim().orEmpty()
                if (sourceText.isEmpty()) return@after
                val songId = argOrNull<String>(1)?.trim().orEmpty()
                // By the time lyrics are assigned the current-song flow already holds the
                // track, so this is a reliable moment to (late-)resolve and hook it.
                anchors.resolveSongFlow()
                anchors.listener.onLyrics(sourceText, songId)
            }
        }
        logger.i("Hooked ${controllerClass.name}.${target.name} lyric entry")
        return true
    }

    private fun installSongProbe(controllerClass: Class<*>) {
        val songClass = loadClass(SONG_CLASS)
        if (songClass == null) {
            logger.w("$SONG_CLASS not found")
            return
        }

        var hooked = 0
        for (method in controllerClass.declaredMethods) {
            if (!Modifier.isStatic(method.modifiers)) continue
            if (method.returnType != Void.TYPE) continue
            val songIndex = findSongCoreIndex(method.parameterTypes, songClass)
            if (songIndex < 0) continue

            method.isAccessible = true
            installSongHook(method, songIndex)
            hooked++
        }

        if (hooked == 0) {
            logger.w("Song callback signature not found; real track info unavailable")
        } else {
            logger.d("Hooked $hooked Song callback(s)")
        }
    }

    private fun installSongHook(method: Method, songIndex: Int) {
        hook(method) {
            after {
                val song = argOrNull<Any>(songIndex) ?: return@after
                anchors.reportSong(song)
            }
        }
    }

    /**
     * Returns the index of `Song` in the parameter list where `(Song, long, long, Long)` starts.
     * Captured receivers may precede it and flag parameters may follow it on R8-merged builds.
     */
    private fun findSongCoreIndex(params: Array<Class<*>>, songClass: Class<*>): Int {
        for (index in params.indices) {
            if (params[index] != songClass) continue
            if (index + 3 >= params.size) continue
            if (params[index + 1] == Long::class.java &&
                params[index + 2] == Long::class.java &&
                params[index + 3] == Long::class.javaObjectType
            ) {
                return index
            }
        }
        return -1
    }

    private fun reportSong(song: Any) {
        val meta = toMeta(song)
        if (meta == null) {
            logger.w("Song.getId() unavailable; skipping track info for this callback")
            return
        }
        listener.onSong(meta)
        if (songFlow == null) resolveSongFlow()
    }

    private fun toMeta(song: Any): SaltSongMeta? {
        val songId = callString(song, "getId")
        if (songId.isEmpty()) return null
        return SaltSongMeta(
            songId = songId,
            title = SaltMetadataSanitizer.cleanTitle(callString(song, "getTitle")),
            artist = SaltMetadataSanitizer.clean(callString(song, "getArtist")),
            album = SaltMetadataSanitizer.clean(callString(song, "getAlbum")),
            durationMs = callLong(song, "getDuration"),
        )
    }

    // ---------------------------------------------------------------------------------------
    // Current-song StateFlow hook
    // ---------------------------------------------------------------------------------------

    /**
     * Locates Salt's mutable current-song StateFlow on `MusicController` by structure: a static
     * field whose type behaves like Kotlin's `MutableStateFlow` (`getValue()`, a `(Object)V`
     * setter and a `(Object, Object)Z` compare-and-set) and whose current value is a `Song`.
     * Once found, hooks its write methods so every current-track change is reported.
     */
    private fun resolveSongFlow(): Any? {
        songFlow?.let { return it }
        return synchronized(songFlowLock) {
            songFlow ?: runCatching { findAndHookSongFlow() }
                .onFailure { logger.w("Current-song StateFlow lookup failed", it) }
                .getOrNull()
        }
    }

    private fun findAndHookSongFlow(): Any? {
        val controller = loadClass(CONTROLLER_CLASS) ?: return null
        val resolvedSongClass = resolveSongClass() ?: return null
        for (field in controller.declaredFields) {
            if (!Modifier.isStatic(field.modifiers)) continue
            val type = field.type
            if (!isMutableStateFlowType(type)) continue
            field.isAccessible = true
            val instance = runCatching { field.get(null) }.getOrNull() ?: continue
            val value = readFlowValue(instance)
            if (value == null || !resolvedSongClass.isInstance(value)) continue
            songFlow = instance
            logger.i("Resolved current-song StateFlow: ${controller.name}.${field.name} (${type.name})")
            hookSongFlow(type)
            return instance
        }
        return null
    }

    private fun isMutableStateFlowType(type: Class<*>): Boolean {
        val hasGetter = type.methods.any { method ->
            method.name == "getValue" &&
                method.parameterTypes.isEmpty() &&
                method.returnType == Any::class.java
        }
        if (!hasGetter) return false
        val declared = type.declaredMethods
        val hasSetter = declared.any { isSetterLike(it) }
        val hasCas = declared.any { isCasLike(it) }
        return hasSetter && hasCas
    }

    private fun isSetterLike(method: Method): Boolean =
        method.parameterTypes.size == 1 &&
            method.parameterTypes[0] == Any::class.java &&
            method.returnType == Void.TYPE

    private fun isCasLike(method: Method): Boolean =
        method.parameterTypes.size == 2 &&
            method.parameterTypes[0] == Any::class.java &&
            method.parameterTypes[1] == Any::class.java &&
            (method.returnType == Boolean::class.javaPrimitiveType ||
                method.returnType == Boolean::class.javaObjectType)

    private fun hookSongFlow(type: Class<*>) {
        synchronized(songFlowLock) {
            if (songFlowHooked) return
            songFlowHooked = true
        }
        runCatching {
            var hooked = 0
            for (method in type.declaredMethods) {
                val newValueIndex = when {
                    isSetterLike(method) -> 0
                    isCasLike(method) -> 1
                    else -> continue
                }
                method.isAccessible = true
                hook(method) {
                    after {
                        try {
                            val receiver: Any? = thisAs<Any>()
                            if (receiver == null || receiver !== anchors.songFlow) return@after
                            val candidate = argOrNull<Any>(newValueIndex) ?: return@after
                            if (!anchors.isSongInstance(candidate)) return@after
                            val candidateId = anchors.callString(candidate, "getId")
                            if (candidateId.isEmpty()) return@after
                            // A failed compare-and-set leaves the previous track in the flow;
                            // only report when the flow actually holds this song now.
                            val current = anchors.readFlowValue(receiver) ?: return@after
                            if (!anchors.isSongInstance(current)) return@after
                            if (anchors.callString(current, "getId") != candidateId) return@after
                            anchors.reportSong(candidate)
                        } catch (ignored: Throwable) {
                            // Never let a bad flow write break the host app.
                        }
                    }
                }
                hooked++
            }
            if (hooked == 0) {
                logger.w("No StateFlow write method found on ${type.name}; current-song hook not installed")
            } else {
                logger.i("Hooked $hooked current-song StateFlow writer(s) on ${type.name}")
            }
        }.onFailure { logger.w("Hooking current-song StateFlow failed", it) }
    }

    private fun readFlowValue(flow: Any): Any? = runCatching {
        val getter = flow.javaClass.methods.firstOrNull { method ->
            method.name == "getValue" && method.parameterTypes.isEmpty()
        } ?: return null
        getter.isAccessible = true
        getter.invoke(flow)
    }.getOrNull()

    private fun resolveSongClass(): Class<*>? {
        songClass?.let { return it }
        val loaded = loadClass(SONG_CLASS) ?: return null
        songClass = loaded
        return loaded
    }

    private fun isSongInstance(value: Any): Boolean =
        resolveSongClass()?.isInstance(value) == true

    // ---------------------------------------------------------------------------------------
    // Reflection helpers
    // ---------------------------------------------------------------------------------------

    private fun findSourceTextField(stringFields: List<Field>): Field? {
        if (stringFields.size == 1) return stringFields.first()
        return stringFields.firstOrNull { it.name == "sourceText" }
    }

    /**
     * Identifies `sourceText` on multi-String-field documents by matching each field's value
     * against the rendered `LyricsDocument(sourceText=...)` text, independent of field renames.
     */
    private fun matchSourceTextField(document: Any): Field? {
        val rendered = document.toString()
        if (!rendered.startsWith(DOCUMENT_ANCHOR)) return null
        val rest = rendered.substring(DOCUMENT_ANCHOR.length)
        for (field in document.javaClass.declaredFields) {
            if (Modifier.isStatic(field.modifiers)) continue
            if (field.type != String::class.java) continue
            field.isAccessible = true
            val value = try {
                field.get(document) as? String
            } catch (ignored: IllegalAccessException) {
                continue
            }
            // Empty fields render as `sourceText=,` and would match any prefix; only match
            // non-empty values so an initial blank document cannot pin the wrong field.
            if (value.isNullOrEmpty()) continue
            if (rest.startsWith("$value,") || rest.startsWith("$value)")) {
                return field
            }
        }
        return null
    }

    private fun collectStringFields(clazz: Class<*>): List<Field> {
        val fields = ArrayList<Field>()
        for (field in clazz.declaredFields) {
            if (Modifier.isStatic(field.modifiers)) continue
            if (field.type != String::class.java) continue
            field.isAccessible = true
            fields.add(field)
        }
        return fields
    }

    private fun apkFingerprint(apkPath: String): Long {
        val file = File(apkPath)
        return (file.length() shl 32) xor (file.lastModified() and 0xFFFF_FFFFL)
    }

    private fun loadClass(name: String): Class<*>? =
        runCatching { context.appClassLoader.loadClass(name) }
            .onFailure { logger.d("Class not loadable: $name (${it.message})") }
            .getOrNull()

    private fun callString(target: Any, methodName: String): String = runCatching {
        val method = Reflect.findMethodExactIfExists(target.javaClass, methodName) ?: return ""
        (Reflect.callMethod(method, target) as? String)?.trim().orEmpty()
    }.getOrDefault("")

    private fun callLong(target: Any, methodName: String): Long = runCatching {
        val method = Reflect.findMethodExactIfExists(target.javaClass, methodName) ?: return 0L
        when (val raw = Reflect.callMethod(method, target)) {
            is Number -> raw.toLong()
            is String -> raw.trim().toLongOrNull() ?: 0L
            else -> 0L
        }
    }.getOrDefault(0L)

    private companion object {
        const val DOCUMENT_CACHE_KEY = "salt_lyrics_document_class_v1"
        const val DOCUMENT_ANCHOR = "LyricsDocument(sourceText="
        const val SONG_CLASS = "com.salt.music.data.entry.Song"
        const val CONTROLLER_CLASS = "com.salt.music.service.MusicController"
    }
}

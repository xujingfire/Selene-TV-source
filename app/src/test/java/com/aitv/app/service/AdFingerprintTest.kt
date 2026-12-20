package com.aitv.app.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random

class AdFingerprintTest {
    @get:Rule val temp = TemporaryFolder()

    private val hashes = listOf(0x5555555555555555L, 0x3333333333333333L, 0x0f0f0f0f0f0f0f0fL)
    private val sound = 0x411877bfac1137a6L
    private fun signature(frames: List<Long> = hashes, audio: Long? = sound, ms: Long = 6_000L) =
        requireNotNull(AdFingerprint.fromHashes(frames, audio, ms))

    @Test
    fun perceptual_hash_ignores_brightness_but_rejects_low_information_frames() {
        val random = Random(867)
        val image = IntArray(1024) { 0x010101 * random.nextInt(15, 230) }
        val brighter = IntArray(1024) { image[it] + 0x101010 }
        val hash = AdFingerprint.perceptualHash(image)
        assertNotNull(hash)
        assertEquals(hash, AdFingerprint.perceptualHash(brighter))
        assertNull(AdFingerprint.perceptualHash(IntArray(1024)))
        assertNull(AdFingerprint.perceptualHash(IntArray(1024) { if (it / 32 in 6..25) 0x808080 else 0 }))
    }

    @Test
    fun insufficient_repeated_and_unreasonably_short_frames_do_not_train_the_library() {
        assertNull(AdFingerprint.fromHashes(hashes.take(1), sound, 6_000))
        assertNull(AdFingerprint.fromHashes(listOf(hashes[0], hashes[0], hashes[2]), sound, 6_000))
        assertNull(AdFingerprint.fromHashes(hashes, sound, 300))
    }

    @Test
    fun every_frame_and_duration_must_match_and_audio_can_veto() {
        val ref = signature()
        assertTrue(ref.matches(signature(hashes.map { it xor 15L }, sound xor 3L, 6_040)))
        assertFalse(ref.matches(signature(ms = 6_300)))
        assertFalse(ref.matches(signature(audio = sound.inv())))
        assertFalse(ref.matches(signature(hashes.reversed())))
        for (index in hashes.indices) {
            val mixed = hashes.toMutableList().apply { this[index] = this[index] xor 255L }
            assertFalse(ref.matches(signature(mixed)))
        }
    }

    @Test
    fun missing_audio_requires_stricter_visual_agreement() {
        val ref = signature(audio = null)
        assertTrue(ref.matches(signature(hashes.map { it xor 3L })))
        assertFalse(ref.matches(signature(hashes.map { it xor 15L })))
        assertFalse(signature(hashes.map { it xor 15L }).matches(ref))
    }

    @Test
    fun pcm_hash_ignores_gain_and_rejects_truncated_or_silent_samples() {
        val rate = 48_000
        fun sample(amplitude: Int, direction: Int = 1) = ShortArray(rate * 384 / 1000) { i ->
            val frequency = 1_200 + direction * (i / (rate * 48 / 1000) - 3) * 230
            (amplitude * sin(2 * PI * frequency * i / rate)).toInt().toShort()
        }
        val soundA = requireNotNull(AdFingerprintAudio.fingerprint(sample(16_000), rate))
        val soundB = requireNotNull(AdFingerprintAudio.fingerprint(sample(16_000, -1), rate))
        assertEquals(soundA, AdFingerprintAudio.fingerprint(sample(8_000), rate))
        assertTrue((soundA xor soundB).countOneBits() > 6)
        assertNull(AdFingerprintAudio.fingerprint(sample(0), rate))
        assertNull(AdFingerprintAudio.fingerprint(ShortArray(32), rate))
    }

    @Test
    fun library_is_local_bounded_and_reusable_across_sources_and_restarts() {
        val file = temp.newFile()
        val first = AdFingerprintLibrary(file, capacity = 2)
        first.remember(signature(), "https://media.example/index.m3u8?token=secret")
        first.remember(signature(), "https://another.example/other.m3u8")
        assertEquals(1, first.count())
        assertFalse(file.readText().contains("example"))
        assertFalse(file.readText().contains("secret"))
        val second = AdFingerprintLibrary(file, capacity = 2)
        assertTrue(second.match(signature()))
        assertTrue(second.hasDuration(6_020L))
        second.remember(signature(ms = 7_000L), "a")
        second.remember(signature(ms = 8_000L), "b")
        val restored = AdFingerprintLibrary(file)
        assertEquals(2, restored.count())
        assertFalse(restored.hasDuration(6_000L))
        assertTrue(restored.match(signature(ms = 8_000L)))
        restored.clear()
        assertEquals(0, AdFingerprintLibrary(file).count())
    }

    @Test
    fun clear_segment_digest_is_duration_checked_persistent_and_revoked_with_its_fingerprint() {
        val file = temp.newFile()
        val first = AdFingerprintLibrary(file)
        val digest = "fe".repeat(32)
        val sample = first.sample(signature(), "https://media.example/old.ts?token=secret", digest)
        first.rememberSamples(listOf(sample)) { true }
        val restored = AdFingerprintLibrary(file)
        assertTrue(restored.matchBytes(digest, 6_020)!!.matches(signature()))
        assertNull(restored.matchBytes(digest, 6_300))
        assertNull(restored.matchBytes("12".repeat(32), 6_000))
        assertFalse(file.readText().contains("secret"))
        restored.forget(listOf(signature()))
        assertNull(AdFingerprintLibrary(file).matchBytes(digest, 6_000))
    }

    @Test
    fun a_stale_batch_cannot_repopulate_the_library_after_clear() {
        val file = temp.newFile()
        val store = AdFingerprintLibrary(file)
        val batch = listOf(signature() to "src", signature(ms = 4_000L) to "src")
        store.rememberAll(batch)
        assertEquals(2, AdFingerprintLibrary(file).count())
        store.clear()
        store.rememberAll(batch) { false }
        assertEquals(0, store.count())
        assertEquals(0, AdFingerprintLibrary(file).count())
    }

    @Test
    fun a_manual_digest_survives_restart_without_frames_and_can_be_revoked() {
        val file = temp.newFile()
        val hash = "a1".repeat(32)
        val sample = AdFingerprintLibrary.Entry(null, 0, hash, 3_000L)
        AdFingerprintLibrary(file).rememberSamples(listOf(sample, sample.copy(digest = "invalid"))) { true }
        val library = AdFingerprintLibrary(file)
        assertEquals(1, library.count())
        assertNotNull(library.manualMatch(hash, 3_001L))
        assertNull(library.manualMatch(hash, 3_100L))
        assertFalse(library.hasDuration(3_000L))
        // 同一素材再次标记时可复用已有画面特征，容忍清单毫秒舍入。
        library.rememberSamples(listOf(sample.copy(signature = signature(ms = 3_001L)))) { true }
        assertNotNull(library.manualMatch(hash, 3_000L)?.signature)
        assertEquals(1, library.count())
        library.forget(emptyList(), setOf(hash))
        assertEquals(0, AdFingerprintLibrary(file).count())
    }

    @Test
    fun corrupt_storage_starts_empty_and_can_be_replaced() {
        val file = temp.newFile().apply { writeText("[{") }
        val store = AdFingerprintLibrary(file)
        assertEquals(0, store.count())
        store.remember(signature(), "provider")
        assertTrue(AdFingerprintLibrary(file).match(signature()))
    }
}

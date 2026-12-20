package com.aitv.app.service

import com.aitv.app.service.AdRecognitionEngine.Features
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test

/** 只注入内存特征与视觉结果，不启动播放器、不发送网络请求。 */
class AdRecognitionEngineTest {
    private val clip = HlsTimelineSegment(0, 17L, "https://example.org/main.ts", 0, 3_241)
    private val digest = "ab".repeat(32)
    private val fp = checkNotNull(AdFingerprint.fromHashes(
        listOf(0x55555555L, 0x33333333L, 0x0f0f0f0fL), null, clip.endMs,
    ))

    private fun engine(
        useLibrary: Boolean = false,
        allowVision: Boolean = true,
        valid: () -> Boolean = { true },
        vision: suspend (String) -> Boolean? = { true },
        sampler: suspend (HlsTimelineSegment, String?, Boolean) -> Features? = { _, _, _ -> Features(null, "jpeg") },
    ) = AdRecognitionEngine(null, useLibrary, allowVision, valid, {}, vision, sampler)

    @Test fun concurrent_requests_and_later_playback_share_extraction_across_signed_urls() = runBlocking {
        var sampled = 0
        var calls = 0
        val ready = CompletableDeferred<Unit>()
        val engine = engine(vision = { calls++; true }) { _, _, _ ->
            sampled++
            ready.await()
            Features(null, "jpeg")
        }
        val other = clip.copy(index = 1, sequence = 18, url = "https://example.org/renamed.ts?token=new")
        val first = async(start = CoroutineStart.UNDISPATCHED) { engine.inspect(clip, digest, false, true) }
        val second = async(start = CoroutineStart.UNDISPATCHED) { engine.inspect(other, digest, false, true) }
        assertFalse(second.isCompleted)
        ready.complete(Unit)
        assertEquals(true, first.await().ad)
        assertEquals(true, second.await().ad)
        assertEquals(true, engine.inspect(other, digest, false, false).ad)
        assertEquals(1, sampled)
        assertEquals(1, calls)
    }

    @Test fun the_same_url_with_changed_bytes_or_duration_cannot_reuse_an_old_verdict() = runBlocking {
        val changed = "cd".repeat(32)
        var calls = 0
        val engine = engine(vision = { ++calls == 1 })
        assertEquals(true, engine.inspect(clip, digest, false, true).ad)
        assertNull(engine.lookup(clip, changed, false))
        assertEquals(false, engine.inspect(clip, changed, false, true).ad)
        assertNull(engine.lookup(clip.copy(endMs = 6000L), digest, false))
        assertEquals(false, engine.inspect(clip, changed, true, true).ad)
        assertEquals(true, engine.lookup(clip, digest, false)?.ad)
        assertEquals(2, calls)
    }

    @Test fun ciphertext_needs_the_same_key_and_effective_iv() = runBlocking {
        var calls = 0
        val engine = engine(vision = { calls++; true })
        val encrypted = clip.copy(keyMethod = HlsDecryptor.Method.AES_128, keyUri = "https://example.org/key")
        val explicit = encrypted.copy(ivHex = "0x000000000000000000000000000000ab")
        for (variant in listOf(encrypted, encrypted.copy(sequence = 18L), explicit,
            explicit.copy(keyUri = "https://example.org/key2"), explicit.copy(ivHex = "0xac"), clip)) {
            assertNull(engine.lookup(variant, digest, false))
            assertEquals(true, engine.inspect(variant, digest, false, true).ad)
        }
        assertEquals(true, engine.inspect(explicit.copy(sequence = 99L), digest, false, true).ad)
        // 非法 IV 会回退到媒体序号，必须与实际解密使用的 IV 一致。
        assertEquals(true, engine.lookup(encrypted.copy(ivHex = "invalid"), digest, false)?.ad)
        assertNull(engine.lookup(encrypted.copy(ivHex = "invalid", sequence = 19L), digest, false))
        assertNull(engine.lookup(explicit.copy(keyMethod = HlsDecryptor.Method.UNSUPPORTED), digest, false))
        assertEquals(6, calls)
    }

    @Test fun ai_requires_both_user_consent_and_permission_for_this_inspection() = runBlocking {
        for ((enabled, permit) in listOf(false to true, true to false)) {
            val engine = engine(allowVision = enabled, vision = { error("不应调用 AI") }) { _, _, _ ->
                error("无可用识别通道时不应抽帧")
            }
            assertNull(engine.inspect(clip, digest, false, permit).ad)
        }
    }

    @Test fun parallel_inspections_share_the_episode_budget_even_if_all_started_before_ai() = runBlocking {
        var calls = 0
        val engine = engine(vision = { calls++; true }) { _, _, _ ->
            yield()
            Features(null, "jpeg")
        }
        val results = List(AdReview.MAX_CHECKS + 5) { i ->
            async(start = CoroutineStart.UNDISPATCHED) {
                engine.inspect(clip, i.toString(16).padStart(64, '0'), false, true)
            }
        }.awaitAll()
        assertEquals(18, calls)
        assertEquals(18, results.count { it.ad == true })
        assertEquals(5, results.count { it.ad == null })
        assertFalse(engine.canRequestVision)
        assertNull(engine.inspect(clip, digest, false, true).ad)
    }

    @Test fun a_negative_audit_overrides_a_known_byte_match_for_the_session() = runBlocking {
        // 仅在此测试的 JVM 内存库临时加入一条样本，不清空其他测试的数据。
        val entry = AdFingerprintStore.sample(fp, clip.url, digest)
        assertFalse(AdFingerprintStore.match(fp))
        AdFingerprintStore.rememberSamples(listOf(entry)) { true }
        try {
            var calls = 0
            val engine = engine(useLibrary = true, vision = { calls++; false }) { _, _, _ -> Features(fp, "jpeg") }
            assertEquals(true, engine.inspect(clip, digest, false, false).ad)
            assertNull(engine.lookup(clip, digest, true))
            val veto = engine.inspect(clip, digest, true, true)
            assertTrue(veto.fromAi)
            assertEquals(false, veto.ad)
            assertEquals(false, engine.inspect(clip, digest, false, true).ad)
            assertEquals(1, calls)
        } finally {
            AdFingerprintStore.forget(listOf(fp))
        }
    }

    @Test fun timeout_keeps_the_fingerprint_but_does_not_turn_it_into_a_verdict() = runBlocking {
        var calls = 0
        val engine = engine(useLibrary = true, vision = {
            check(++calls == 1)
            awaitCancellation()
        }) { _, _, _ -> Features(fp, "jpeg") }
        assertNull(withTimeoutOrNull(150L) { engine.inspect(clip, digest, true, true) })
        val cached = checkNotNull(engine.lookup(clip, digest, false))
        assertSame(fp, cached.signature)
        assertNull(cached.ad)
        assertFalse(cached.fromAi)
        assertNull(engine.inspect(clip, digest, false, true).ad)
        assertEquals(1, calls)
    }

    @Test fun missing_cache_file_does_not_block_a_later_successful_inspection() = runBlocking {
        var samples = 0
        val engine = engine { _, _, _ -> if (++samples == 1) null else Features(null, "jpeg") }
        assertNull(engine.inspect(clip, digest, false, true).ad)
        assertNull(engine.lookup(clip, digest, false))
        assertEquals(true, engine.inspect(clip, digest, false, true).ad)
        assertEquals(2, samples)
    }

    @Test fun cancellation_during_sampling_releases_the_slot_without_a_verdict() = runBlocking {
        var samples = 0
        val engine = engine { _, _, _ ->
            if (++samples == 1) awaitCancellation()
            Features(null, "jpeg")
        }
        val first = async(start = CoroutineStart.UNDISPATCHED) { engine.inspect(clip, digest, false, true) }
        first.cancelAndJoin()
        assertNull(engine.lookup(clip, digest, false))
        assertEquals(true, engine.inspect(clip, digest, false, true).ad)
        assertEquals(2, samples)
    }

    @Test fun invalidated_session_drops_the_inflight_vision_verdict() = runBlocking {
        var valid = true
        val engine = engine(valid = { valid }, vision = { valid = false; true })
        assertNull(engine.inspect(clip, digest, false, true).ad)
        assertNull(engine.lookup(clip, digest, false)?.ad)
    }
}

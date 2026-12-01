package com.lagradost.desktop.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

class SubtitleAddressTest {
    private fun same(a: String, b: String) = assertEquals(SubtitleAddress.canonical(a), SubtitleAddress.canonical(b))
    private fun different(a: String, b: String) = assertNotEquals(SubtitleAddress.canonical(a), SubtitleAddress.canonical(b))

    @Test fun signingIsLeftOut() {
        same("https://cdn.example.com/subs/ep1.en.vtt?token=abc&expires=1700000000", "https://CDN.example.com/subs/ep1.en.vtt?token=xyz&expires=1700009999")
        same("https://s3.example.com/a/b.srt?X-Amz-Signature=1&X-Amz-Expires=600", "https://s3.example.com/a/b.srt")
        // short names count as signing on a subtitle file only
        same("https://cdn.example.com/ep1.vtt?e=1700&h=ab12", "https://cdn.example.com/ep1.vtt?h=ff00&e=1800")
    }

    @Test fun aProxyAroundTheFileIsTakenOff() {
        same("https://proxy.example.net/fetch?url=https%3A%2F%2Fcdn.example.com%2Fep1.vtt%3Ftoken%3Dq", "https://cdn.example.com/ep1.vtt?token=r")
    }

    @Test fun whatChoosesTheFileIsKept() {
        different("https://cdn.example.com/sub.php?id=1", "https://cdn.example.com/sub.php?id=2")
        // "h" may pick the file on an address that is not a subtitle file name
        different("https://cdn.example.com/get?h=1", "https://cdn.example.com/get?h=2")
        different("https://cdn.example.com/ep1.vtt", "https://cdn.example.com/ep2.vtt")
    }
}

package com.lagradost.desktop.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class DashTimelineTest {

    private fun liveMpd(timelineBody: String, media: String = "seg-\$Time\$.m4s", timescale: Long = 1000L): String =
        """<MPD><Period><AdaptationSet><Representation id="1">
            |<SegmentTemplate media="$media" timescale="$timescale">
            |<SegmentTimeline>$timelineBody</SegmentTimeline>
            |</SegmentTemplate></Representation></AdaptationSet></Period></MPD>""".trimMargin()

    @Test
    fun parsesNormalManifest() {
        val mpd = liveMpd("""<S t="1000" d="2000" r="3"/>""")
        val tl = DashTimeline.parse(mpd)
        assertNotNull(tl)
        assertEquals(1, tl.tracks.size)
        val track = tl.tracks.first()
        assertEquals(7000L, track.newest(0L))
        assertEquals(listOf(3000L, 5000L), track.following(1000L, 2, 0L))
    }

    @Test
    fun acceptsSegmentCountAtExactLimit() {
        val mpd = liveMpd("""<S d="1" r="${DashTimeline.MAX_SEGMENTS - 1}"/>""", timescale = 1L)
        val tl = DashTimeline.parse(mpd)
        assertNotNull(tl)
        assertEquals(DashTimeline.MAX_SEGMENTS - 1, tl.tracks.first().newest(0L))
    }

    @Test
    fun rejectsRepeatJustAboveMaxSegments() {
        val mpd = liveMpd("""<S d="1" r="${DashTimeline.MAX_SEGMENTS}"/>""", timescale = 1L)
        assertNull(DashTimeline.parse(mpd))
    }

    @Test
    fun rejectsHugeRepeatWithoutOom() {
        val mpd = liveMpd("""<S d="1" r="50000000"/>""", timescale = 1L)
        assertNull(DashTimeline.parse(mpd))
    }

    @Test
    fun rejectsLongMaxValueRepeatWithoutOverflow() {
        val mpd = liveMpd("""<S d="1" r="${Long.MAX_VALUE}"/>""", timescale = 1L)
        assertNull(DashTimeline.parse(mpd))
    }

    @Test
    fun rejectsCumulativeEntriesExceedingMaxSegments() {
        val half = DashTimeline.MAX_SEGMENTS / 2
        val mpd = liveMpd("""<S d="1" r="$half"/><S d="1" r="$half"/>""", timescale = 1L)
        assertNull(DashTimeline.parse(mpd))
    }

    @Test
    fun skipsOversizedTrackWhileKeepingValidTrack() {
        val mpd = """
            <MPD><Period><AdaptationSet>
              <Representation id="bad">
                <SegmentTemplate media="bad-${'$'}Time${'$'}.m4s" timescale="1">
                  <SegmentTimeline><S d="1" r="50000000"/></SegmentTimeline>
                </SegmentTemplate>
              </Representation>
              <Representation id="good">
                <SegmentTemplate media="good-${'$'}Time${'$'}.m4s" timescale="1">
                  <SegmentTimeline><S t="10" d="2" r="2"/></SegmentTimeline>
                </SegmentTemplate>
              </Representation>
            </AdaptationSet></Period></MPD>
        """.trimIndent()
        val tl = DashTimeline.parse(mpd)
        assertNotNull(tl)
        assertEquals(1, tl.tracks.size)
        assertEquals("good", tl.tracks.first().id)
        assertEquals(14L, tl.tracks.first().newest(0L))
    }

    @Test
    fun matchesProxiedTemplateWithRotatingAuthQueryToken() {
        val mpd = """
            <MPD><Period><AdaptationSet>
              <SegmentTemplate timescale="600"
                media="b0/Star_Sports_1_BTS-${'$'}RepresentationID${'$'}-${'$'}Time${'$'}.dash?__hdnea__=st=100~hmac=aaa">
                <SegmentTimeline><S t="1078131375845" d="1200" r="4"/></SegmentTimeline>
              </SegmentTemplate>
              <Representation id="video=2702400" bandwidth="2702400"/>
            </AdaptationSet></Period></MPD>
        """.trimIndent()
        val tl = DashTimeline.parse(mpd)
        assertNotNull(tl)
        val matched = tl.match("Star_Sports_1_BTS-video=2702400-1078131375845.dash?__hdnea__=st=200~hmac=bbb")
        assertNotNull(matched)
        assertEquals("video=2702400", matched.first.id)
        assertEquals(1078131375845L, matched.second)
        assertEquals(
            "Star_Sports_1_BTS-video=2702400-1078131377045.dash?__hdnea__=st=200~hmac=bbb",
            matched.first.withValue("Star_Sports_1_BTS-video=2702400-1078131375845.dash?__hdnea__=st=200~hmac=bbb", 1078131377045L),
        )
    }

    @Test
    fun matchesTimeTokenInsideQueryString() {
        val mpd = liveMpd("""<S t="1000" d="2000" r="3"/>""", media = "seg.m4s?t=\$Time\$&amp;k=1")
        val tl = DashTimeline.parse(mpd)
        assertNotNull(tl)
        val matched = tl.match("seg.m4s?t=3000&k=1")
        assertNotNull(matched)
        assertEquals(3000L, matched.second)
        assertEquals("seg.m4s?t=5000&k=1", matched.first.withValue("seg.m4s?t=3000&k=1", 5000L))
    }
}

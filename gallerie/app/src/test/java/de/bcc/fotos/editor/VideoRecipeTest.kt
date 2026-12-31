package de.bcc.fotos.editor

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

/** Same cases as bcc-platform/web/apps/nas/src/photos/editor/videoRecipe.test.ts. */
class VideoRecipeTest {
    private fun j(s: String) = JSONObject(s)
    private fun parse(s: String, dur: Double? = null) = VideoRecipe.parse(j(s), dur)

    @Test fun emptyIsIdentity() {
        val r = parse("{}")
        assertEquals(VideoRecipe(null, false, 0, listOf(0.0, 0.0, 1.0, 1.0), 1.0), r)
        assertEquals(true, r.isIdentity())
        assertEquals(false, parse("{\"mute\":true}").isIdentity())
        assertEquals(listOf(0.25, 0.5, 1.0, 1.5, 2.0), VIDEO_SPEEDS)
        assertEquals(VideoRecipe(null, false, 0, listOf(0.0, 0.0, 1.0, 1.0), 1.0), VideoRecipe.parse(null))
    }

    @Test fun trimClampedTooShortOrBackwardsDropped() {
        assertEquals(null, parse("{\"trim\":[2,1]}").trim)
        assertEquals(null, parse("{\"trim\":[1,1.3]}").trim)
        assertEquals(listOf(0.0, 5.0), parse("{\"trim\":[-1,5]}").trim)
        assertEquals(listOf(1.0, 10.0), parse("{\"trim\":[1,99]}", 10.0).trim)
        assertEquals(listOf(1.2346, 4.0), parse("{\"trim\":[1.23456,4]}").trim)
        assertEquals(null, parse("{\"trim\":\"x\"}").trim)
    }

    @Test fun unknownSpeedRotationBadCropFallBack() {
        assertEquals(1.0, parse("{\"speed\":3}").speed, 0.0)
        assertEquals(0.5, parse("{\"speed\":0.5}").speed, 0.0)
        assertEquals(0, parse("{\"rot\":45}").rot)
        assertEquals(270, parse("{\"rot\":270}").rot)
        assertEquals(listOf(0.0, 0.0, 1.0, 1.0), parse("{\"crop\":[0.5,0,0.5,1]}").crop)
        assertEquals(listOf(0.0, 0.0, 1.0, 1.0), parse("{\"crop\":[0,0,0.04,1]}").crop)
        assertEquals(listOf(0.1, 0.2, 0.6, 0.9), parse("{\"crop\":[0.1,0.2,0.6,0.9]}").crop)
        assertEquals(false, parse("{\"mute\":\"yes\"}").mute)
    }

    @Test fun fourTurnsAreTheStartCropTurnsWithPicture() {
        val r = parse("{\"crop\":[0.1,0.2,0.6,0.9],\"trim\":[1,3]}")
        val t1 = turnVideo(r)
        assertEquals(90, t1.rot)
        assertEquals(listOf(0.1, 0.1, 0.8, 0.6), t1.crop)
        assertEquals(r, turnVideo(turnVideo(turnVideo(t1))))
    }

    @Test fun outputSizeTurnedThenCroppedAlwaysEven() {
        assertEquals(540 to 1920, videoOut(parse("{\"rot\":90,\"crop\":[0,0,0.5,1]}"), 1920, 1080))
        assertEquals(1920 to 1080, videoOut(parse("{}"), 1921, 1081))
        assertEquals(332 to 332, videoOut(parse("{\"crop\":[0,0,0.3333,0.3333]}"), 1000, 1000))
        assertEquals(2 to 2, videoOut(parse("{\"crop\":[0,0,0.05,0.05]}"), 20, 20))
    }

    @Test fun durationAndSound() {
        assertEquals(3.0, videoDuration(parse("{\"trim\":[2,8],\"speed\":2}"), 30.0), 1e-9)
        assertEquals(12.5, videoDuration(parse("{}"), 12.5), 1e-9)
        assertEquals(20.0, videoDuration(parse("{\"speed\":0.5}"), 10.0), 1e-9)
        assertEquals(true, hasSound(parse("{}")))
        assertEquals(false, hasSound(parse("{\"speed\":0.5}")))
        assertEquals(false, hasSound(parse("{\"mute\":true}")))
    }

    @Test fun jsonRoundTripMatchesTheWebShape() {
        val r = parse("{\"trim\":[1,3],\"mute\":true,\"rot\":90,\"crop\":[0.1,0.2,0.6,0.9],\"speed\":2}")
        val o = r.toJson()
        assertEquals(1, o.getInt("v"))
        assertEquals("video", o.getString("t"))
        assertEquals(r, VideoRecipe.parse(JSONObject(o.toString())))
        assertEquals(JSONObject.NULL, parse("{}").toJson().get("trim"))
        assertEquals(JSONArray(listOf(0.0, 0.0, 1.0, 1.0)).toString(), parse("{}").toJson().getJSONArray("crop").toString())
    }

    @Test fun stabIsOnlyTrueAndCountsAsAnEdit() {
        assertEquals(false, parse("{}").stab)
        assertEquals(true, parse("{\"stab\":true}").stab)
        assertEquals(false, parse("{\"stab\":1}").stab)
        assertEquals(false, parse("{\"stab\":true}").isIdentity())
        assertEquals(true, VideoRecipe.parse(JSONObject(parse("{\"stab\":true}").toJson().toString())).stab)
        assertEquals(false, parse("{}").toJson().getBoolean("stab"))
    }
}

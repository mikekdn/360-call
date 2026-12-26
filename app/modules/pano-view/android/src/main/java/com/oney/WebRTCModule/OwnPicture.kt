package com.oney.WebRTCModule

import org.webrtc.MediaStreamTrack

/**
 * Gives react-native-webrtc a picture made on this phone, so that the calls can send it like one of
 * its own. (It stands in the library's own package, because some of what it needs is open only there.)
 */
object OwnPicture {
    /** [done] gets what the calls' code needs to find the picture (OwnTrack in PanoView.tsx), or null. */
    fun give(calls: WebRTCModule, maker: AbstractVideoCaptureController, done: (Map<String, Any?>?) -> Unit) = ThreadUtils.runOnExecutor {
        val track = runCatching { calls.createVideoTrack(maker) }.getOrNull()
        if (track == null) done(null)
        else calls.createStream(arrayOf<MediaStreamTrack>(track)) { stream, tracks -> done(mapOf("streamId" to stream, "track" to tracks[0].toHashMap())) }
    }
}

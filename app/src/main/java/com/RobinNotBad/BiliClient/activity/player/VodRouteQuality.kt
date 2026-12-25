package com.RobinNotBad.BiliClient.activity.player

import com.RobinNotBad.BiliClient.player.DashAudioFollower
import com.RobinNotBad.BiliClient.player.DashPlaybackProxy
import com.RobinNotBad.BiliClient.player.DashPreload
import com.RobinNotBad.BiliClient.player.DashTracks
import com.RobinNotBad.BiliClient.player.VodRequest
import tv.danmaku.ijk.media.player.IjkMediaPlayer

/** 用户请求的档位与合流实际提供的档位独立保存，回退时再切换显示值。 */
internal data class VodRouteQuality(val requested: Int, val servedMuxed: Int) {
    val muxedDisplay: Int get() = servedMuxed.takeIf { it > 0 } ?: requested
}

internal class DashRoute(
    val source: VodRequest,
    val original: String,
    val tracks: DashTracks,
    val compat: Boolean = DashPlaybackProxy.needsCompat(),
    var preload: DashPreload? = null
)

/** 每个播放器独立持有一路点播。只在主线程更改，异步回调必须校验发起时的代次。 */
internal class VodRoutingState {
    @Volatile var quality = VodRouteQuality(0, 0)
    var route: DashRoute? = null
    var proxy: DashPlaybackProxy? = null
    var owner: IjkMediaPlayer? = null
    var audioFollower: DashAudioFollower? = null
    var bypassRelayFor: String? = null
    var pauseOnPrepared = false
    var resolvedUrl: String? = null
    var fetchingUrl: String? = null
    var preparing: IjkMediaPlayer? = null
    var heights: Map<Int, Int> = emptyMap()
    var fetchingTracks = false
    var switchToken = 0
    var prepareToken = 0
    var recoveryToken = 0
    @Volatile var navigationToken = 0

    fun detach() {
        owner = null
        audioFollower = null
        proxy?.close()
        proxy = null
    }

    fun invalidate() {
        prepareToken++
        switchToken++
        recoveryToken++
        fetchingUrl = null
        preparing = null
        fetchingTracks = false
    }

    fun reset() {
        navigationToken++
        invalidate()
        detach()
        bypassRelayFor = null
        resolvedUrl = null
        heights = emptyMap()
        pauseOnPrepared = false
        route = null
    }
}

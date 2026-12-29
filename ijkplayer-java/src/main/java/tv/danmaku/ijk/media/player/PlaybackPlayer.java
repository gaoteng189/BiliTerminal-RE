package tv.danmaku.ijk.media.player;

/** 普通点播页两个播放后端共用的控制和只读统计。时间差的单位为秒。 */
public interface PlaybackPlayer extends IMediaPlayer {
    void setSpeed(float speed);
    float getSpeed(float fallback);
    int getVideoDecoder();
    float getVideoOutputFramesPerSecond();
    float getVideoDecodeFramesPerSecond();
    long getVideoCachedDuration();
    long getAudioCachedDuration();
    float getAvDelay();
    float getAvDiff();
    long getTcpSpeed();
}

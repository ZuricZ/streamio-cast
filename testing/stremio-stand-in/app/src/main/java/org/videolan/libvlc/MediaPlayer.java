package org.videolan.libvlc;

import android.widget.VideoView;

import org.videolan.libvlc.interfaces.IMedia;

/**
 * Stub of libVLC's MediaPlayer with the same method names, playing through a VideoView. The real
 * library keeps these names because its native code calls them.
 */
public class MediaPlayer {
    private final VideoView view;
    private boolean released;

    public MediaPlayer(VideoView view) {
        this.view = view;
    }

    public void setMedia(IMedia media) {
        view.setVideoURI(media.getUri());
    }

    public void play() {
        view.start();
    }

    public void pause() {
        view.pause();
    }

    public long getTime() {
        return view.getCurrentPosition();
    }

    public void setTime(long time) {
        view.seekTo((int) time);
    }

    public boolean isReleased() {
        return released;
    }

    public void release() {
        released = true;
        view.stopPlayback();
    }
}

package org.videolan.libvlc;

import android.net.Uri;

import org.videolan.libvlc.interfaces.IMedia;

/** Stub of libVLC's Media. */
public class Media implements IMedia {
    private final Uri uri;

    public Media(Object libVlc, Uri uri) {
        this.uri = uri;
    }

    @Override
    public Uri getUri() {
        return uri;
    }
}

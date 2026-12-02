package org.xtreamplayer.app;

/** YouTube's own site inside PanGaze: the same screen as Spotify's (WebAppActivity), as its own task. */
public class YouTubeActivity extends WebAppActivity {
    @Override String site() { return "youtube"; }
}

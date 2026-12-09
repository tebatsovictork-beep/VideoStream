// FILE 2: package com.example.groupassignment.controller;.txt
package com.example.groupassignment.controller;

import com.example.groupassignment.model.Movie;
import com.example.groupassignment.model.MovieCatalog;
import com.example.groupassignment.model.PlaybackStatus;
import com.example.groupassignment.model.PlayerModel;
import com.example.groupassignment.service.PlayerServer;
import com.example.groupassignment.service.SoundManager;
import com.example.groupassignment.service.SoundManager.Sfx;
import com.example.groupassignment.view.PlayerView;
import javafx.animation.Animation;
import javafx.animation.KeyFrame;
import javafx.animation.Timeline;
import javafx.application.HostServices;
import javafx.concurrent.Worker;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import javafx.scene.web.WebEngine;
import javafx.stage.Stage;
import javafx.util.Duration;

import java.io.IOException;
import java.util.Locale;

// This class acts as the brain for the Player Screen. It controls the HTML/YouTube video.
public class PlayerController
{
    // Time limits: minimum time to show a loading spinner, and maximum time to wait for YouTube before failing
    private static final long MIN_LOADING_MS = 1600;
    private static final long LOAD_TIMEOUT_MS = 18000;
    // Pretend to be a normal web browser (Chrome) so YouTube doesn't block the request
    private static final String USER_AGENT = System.getProperty("stream.userAgent",
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Safari/537.36");

    // Variables to hold all the tools the controller needs to do its job
    private final PlayerModel model;
    private final MovieCatalog catalog;
    private final PlayerServer server;
    private final SoundManager sound;
    private final HostServices hostServices;
    private final Stage stage;
    private final Navigator navigator;
    private final PlayerView view;
    private final WebEngine engine; // This is the invisible web browser that runs the HTML file
    private final Timeline poll;    // A timer that runs repeatedly to check the video status

    private long openedAt;
    private long readyAt;
    private boolean serverUp;

    // The Constructor: Sets everything up when the player is created
    public PlayerController(PlayerModel model, MovieCatalog catalog, PlayerServer server, SoundManager sound,
                            HostServices hostServices, Stage stage, Navigator navigator)
    {
        this.model = model;
        this.catalog = catalog;
        this.server = server;
        this.sound = sound;
        this.hostServices = hostServices;
        this.stage = stage;
        this.navigator = navigator;
        this.view = new PlayerView(model);
        this.engine = view.getEngine();
        engine.setUserAgent(USER_AGENT);

        // Set up the timer to check the video state every 250 milliseconds (4 times a second)
        poll = new Timeline(new KeyFrame(Duration.millis(250), e -> poll()));
        poll.setCycleCount(Animation.INDEFINITE); // Run forever

        // If the HTML page fails to load, show an error
        engine.getLoadWorker().stateProperty().addListener((o, a, state) -> {
            if (state == Worker.State.FAILED && model.getStatus() == PlaybackStatus.LOADING) {fail("The player page could not be loaded.");}
        });

        // Update the model if the user toggles fullscreen
        stage.fullScreenProperty().addListener((o, a, full) -> model.cinemaProperty().set(full));

        wireView();
    }

    public PlayerView getView() {return view;}

    // Connect all the buttons on the screen to their specific actions
    private void wireView()
    {
        view.setOnBack(navigator::closePlayer);
        view.setOnTogglePlay(this::togglePlay);
        view.setOnSkip(this::skip);
        view.setOnSeek(this::seekFraction);
        view.setOnVolume(this::setVolume);
        view.setOnToggleMute(this::toggleMute);
        view.setOnToggleFullscreen(this::toggleFullscreen);
        view.setOnRetry(() -> {
            if (model.getMovie() != null) {
                open(model.getMovie());
            }
        });
        // If the user clicks "Watch on YouTube", open it in their default web browser
        view.setOnOpenExternal(() -> {
            if (model.getMovie() != null) {
                hostServices.showDocument(model.getMovie().getYouTubeUrl());
            }
        });
        view.setOnSelectRelated(this::open);
    }

    // ---------------------------------------------------------------------------- open / close

    // Called when the user clicks a movie card to start playing it
    public void open(Movie movie)
    {
        model.begin(movie);
        view.setRelated(catalog.related(movie, 5)); // Show 5 related movies on the side
        openedAt = System.currentTimeMillis();
        readyAt = 0;

        try
        {
            if (!serverUp) {
                server.start();
                serverUp = true;
            }
            // Tell the invisible browser to load the HTML file with the specific video ID
            engine.load(server.urlFor(movie.getTrailerId()));
            poll.play(); // Start the timer that checks the video status
        }
        catch (IOException | RuntimeException e) {fail("Could not start the local player: " + e.getMessage());}
    }

    // Called when the user clicks the "Back" button
    public void close()
    {
        poll.stop(); // Stop checking the video status
        engine.load("about:blank");   // Load a blank page to stop the video and audio immediately
        if (stage.isFullScreen()) {
            stage.setFullScreen(false);
        }
        model.end();
    }

    // -------------------------------------------------------------------------------- polling

    // This method runs 4 times a second to check on the video
    private void poll() {
        PlaybackStatus status = model.getStatus();
        if (status == PlaybackStatus.ERROR || status == PlaybackStatus.IDLE) {
            return;
        }
        long now = System.currentTimeMillis();

        // Call the JavaScript function to get the current state of the video
        Object raw = js("streamState()");
        if (!(raw instanceof String))
        {
            // If YouTube hasn't responded after 18 seconds, show an error
            if (now - openedAt > LOAD_TIMEOUT_MS) {fail("YouTube did not respond. Check your internet connection and try again.");}
            return;
        }

        // Split the string (e.g., "1|2|45.5|120|80|0|") into pieces
        String[] p = ((String) raw).split("\\|", -1);
        if (p.length < 7) {return;}

        // Read the values from the array
        boolean ready = "1".equals(p[0]);
        int yt = parseInt(p[1], -2); // YouTube's state code (1=playing, 2=paused, etc.)
        double time = parseDouble(p[2]);
        double duration = parseDouble(p[3]);
        String err = p[6];

        // If there is an error, stop and show it to the user
        if (!err.isEmpty()) {fail(describeError(err));return;}

        // If it's not ready yet, check if it timed out
        if (!ready) {
            if (now - openedAt > LOAD_TIMEOUT_MS)
            {
                fail("YouTube did not respond. Check your internet connection and try again.");
            }
            return;
        }

        // The first time it becomes ready, sync the volume
        if (readyAt == 0)
        {
            readyAt = now;
            pushVolume();
        }

        // Update the model with the current time and duration
        model.currentTimeProperty().set(time);
        if (duration > 0) {model.durationProperty().set(duration);}

        // Make sure the loading animation is shown for at least 1.6 seconds
        boolean minShown = now - openedAt >= MIN_LOADING_MS;

        // Translate YouTube's state code into our App's state
        switch (yt)
        {
            case 1 -> {                                   // playing
                if (minShown && status != PlaybackStatus.PLAYING)
                {
                    if (status == PlaybackStatus.LOADING) {sound.play(Sfx.PLAY);}
                    model.setStatus(PlaybackStatus.PLAYING);
                }
            }
            case 3 -> {                                   // buffering
                if (status == PlaybackStatus.PLAYING) {model.setStatus(PlaybackStatus.BUFFERING);}
            }
            case 2 -> {                                   // paused
                if (minShown && status != PlaybackStatus.PAUSED) {model.setStatus(PlaybackStatus.PAUSED);}
            }
            case 0 -> model.setStatus(PlaybackStatus.ENDED);
            default -> {
                // If autoplay is blocked by the browser, force it to play after a few seconds
                if (status == PlaybackStatus.LOADING && now - readyAt > 4000 && minShown)
                {
                    js("streamPlay()");
                    if (now - readyAt > 7000) {model.setStatus(PlaybackStatus.PAUSED);}
                }
            }
        }
        // If it was buffering but is now playing, update the state
        if (yt == 1 && status == PlaybackStatus.BUFFERING) {
            model.setStatus(PlaybackStatus.PLAYING);
        }
    }

    // Stop everything and show an error message
    private void fail(String message)
    {
        poll.stop();
        sound.play(Sfx.ERROR);
        model.fail(message);
    }

    // Translate technical YouTube error codes into human-readable messages
    private static String describeError(String code)
    {
        return switch (code.toUpperCase(Locale.ROOT))
        {
            case "YT100" -> "This trailer was removed or made private on YouTube.";
            case "YT101", "YT150" -> "The owner of this trailer does not allow it to be played inside other apps.";
            case "YT153" -> "YouTube rejected the embedded player (error 153).";
            case "YT2" -> "The trailer id in movies.csv is not a valid YouTube video id.";
            case "NET" -> "Could not reach YouTube. Check your internet connection and try again.";
            default -> "The trailer could not be played (" + code + ").";
        };
    }

    // ------------------------------------------------------------------------------- commands

    // Runs when the user clicks the Play/Pause button
    private void togglePlay()
    {
        switch (model.getStatus())
        {
            case PLAYING, BUFFERING ->
            {
                js("streamPause()"); // Tell the web page to pause
                model.setStatus(PlaybackStatus.PAUSED);
                sound.play(Sfx.PAUSE);
            }
            case PAUSED, LOADING ->
            {
                js("streamPlay()"); // Tell the web page to play
                if (model.getStatus() == PlaybackStatus.PAUSED) {
                    model.setStatus(PlaybackStatus.PLAYING);
                }
                sound.play(Sfx.PLAY);
            }
            case ENDED ->
            {
                js("streamSeek(0)"); // Jump back to the start
                js("streamPlay()");  // Play again
                model.setStatus(PlaybackStatus.PLAYING);
                sound.play(Sfx.PLAY);
            }
            default -> { }
        }
    }

    // Jump forward or backward by a certain number of seconds
    private void skip(int seconds)
    {
        double target = Math.max(0, model.getCurrentTime() + seconds);

        if (model.getDuration() > 0) {target = Math.min(target, model.getDuration() - 0.5);}

        js("streamSeek(" + target + ")");
        model.currentTimeProperty().set(target);
    }

    // Jump to a specific point in the video (used by the progress bar slider)
    private void seekFraction(double fraction)
    {
        if (model.getDuration() <= 0) {return;}

        double target = fraction * model.getDuration();
        js("streamSeek(" + target + ")");
        model.currentTimeProperty().set(target);

        if (model.getStatus() == PlaybackStatus.ENDED)
        {
            js("streamPlay()");
            model.setStatus(PlaybackStatus.PLAYING);
        }
    }

    // Change the volume
    private void setVolume(double fraction)
    {
        model.volumeProperty().set(fraction);
        if (fraction > 0 && model.isMuted()) {model.mutedProperty().set(false);} // Unmute if the user slides the volume up

        pushVolume();
    }

    // Mute or unmute the video
    private void toggleMute() {
        model.mutedProperty().set(!model.isMuted());
        pushVolume();
    }

    // Send the current volume and mute status to the HTML web page
    private void pushVolume() {
        js("streamVolume(" + Math.round(model.getVolume() * 100) + ")");
        js("streamMute(" + model.isMuted() + ")");
    }

    /*private void pushVolume()
    {
        int vol = model.isMuted() ? 0 : (int) Math.round(model.getVolume() * 100);
        js("streamVolume(" + vol + ")");
        js("streamMute(" + model.isMuted() + ")");
    }*/

    // Toggle full screen mode on or off
    private void toggleFullscreen() {
        stage.setFullScreenExitHint("Press ESC to leave full screen");
        stage.setFullScreen(!stage.isFullScreen());
    }

    // Handles keyboard shortcuts while the player is open. Returns true if the key was used.
    public boolean handleKey(KeyEvent e) {
        if (e.getCode() == KeyCode.SPACE || e.getCode() == KeyCode.K) {
            togglePlay();
        } else if (e.getCode() == KeyCode.LEFT) {
            skip(-10);
        } else if (e.getCode() == KeyCode.RIGHT) {
            skip(10);
        } else if (e.getCode() == KeyCode.M) {
            toggleMute();
        } else if (e.getCode() == KeyCode.F) {
            toggleFullscreen();
        } else if (e.getCode() == KeyCode.ESCAPE && !stage.isFullScreen()) {
            navigator.closePlayer();
        } else {
            return false;
        }
        return true;
    }

    // --------------------------------------------------------------------------------- helpers

    // Runs a JavaScript command inside the invisible web browser
    private Object js(String code) {
        try {
            return engine.executeScript(code);
        } catch (RuntimeException ex) {
            return null;      // page not ready yet / JS error: the next poll will retry
        }
    }

    // Safely convert a string to an integer
    private static int parseInt(String s, int fallback) {
        try {
            return (int) Math.round(Double.parseDouble(s));
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    // Safely convert a string to a decimal number
    private static double parseDouble(String s) {
        try {
            double v = Double.parseDouble(s);
            return Double.isNaN(v) ? 0 : v;
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    // Clean up everything when the app closes
    public void shutdown() {
        poll.stop();
        engine.load("about:blank");
        server.stop();
    }
}
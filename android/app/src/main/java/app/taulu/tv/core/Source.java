package app.taulu.tv.core;

/** Veri kaynağı (Spotify, hava durumu, AirPlay izleyici...). Hub'a patchX ile yazar. */
public interface Source {
    void start(Hub hub);
    void stop();
}

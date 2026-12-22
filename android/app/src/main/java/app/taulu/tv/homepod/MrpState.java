package app.taulu.tv.homepod;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Tracks "what is playing" from incoming MRP ProtocolMessages. Mirrors pyatv's
 * player_state.PlayerStateManager and the metadata/position derivation in pyatv's mrp/__init__.py.
 */
public final class MrpState {
    static final String DEFAULT_PLAYER_ID = "MediaRemote-DefaultPlayer";

    // PlaybackState enum
    private static final int PS_PLAYING = 1;
    private static final int PS_PAUSED = 2;
    private static final int PS_SEEKING = 5;

    /** Seconds between 1970-01-01 and 2001-01-01 (CFAbsoluteTime epoch). */
    private static final double CF_EPOCH_OFFSET_SEC = 978307200.0;

    /** Immutable view of the active player. */
    public static final class Snapshot {
        public final boolean valid;
        public final int playbackState;
        public final boolean playing;
        public final String title, artist, album, contentIdentifier, bundleIdentifier;
        public final double durationSec;
        public final double positionSec;
        public final double playbackRate;

        Snapshot(boolean valid, int playbackState, boolean playing, String title, String artist,
                 String album, String contentIdentifier, String bundleIdentifier,
                 double durationSec, double positionSec, double playbackRate) {
            this.valid = valid;
            this.playbackState = playbackState;
            this.playing = playing;
            this.title = title;
            this.artist = artist;
            this.album = album;
            this.contentIdentifier = contentIdentifier;
            this.bundleIdentifier = bundleIdentifier;
            this.durationSec = durationSec;
            this.positionSec = positionSec;
            this.playbackRate = playbackRate;
        }

        @Override
        public String toString() {
            return "Snapshot{valid=" + valid + ", state=" + playbackState + ", playing=" + playing
                    + ", title=" + title + ", artist=" + artist + ", album=" + album
                    + ", dur=" + durationSec + ", pos=" + positionSec + ", rate=" + playbackRate
                    + ", bundle=" + bundleIdentifier + "}";
        }
    }

    // ---- internal model ----

    /** ContentItemMetadata subset; null = field not present. */
    private static final class Meta {
        String title, album, artist, contentIdentifier;
        Double duration, elapsedTime, elapsedTimeTimestamp, playbackRate;

        static Meta parse(Proto.Reader r) throws IOException {
            Meta m = new Meta();
            while (r.next()) {
                switch (r.field()) {
                    case 1: m.title = r.string(); break;
                    case 6: m.album = r.string(); break;
                    case 7: m.artist = r.string(); break;
                    case 14: m.duration = r.doubleValue(); break;
                    case 35: m.elapsedTime = r.doubleValue(); break;
                    case 39: m.playbackRate = (double) r.floatValue(); break;
                    case 44: m.contentIdentifier = r.string(); break;
                    case 74: m.elapsedTimeTimestamp = r.doubleValue(); break;
                    default: r.skip();
                }
            }
            return m;
        }

        /** Protobuf MergeFrom semantics for singular fields: set fields override. */
        void merge(Meta o) {
            if (o.title != null) title = o.title;
            if (o.album != null) album = o.album;
            if (o.artist != null) artist = o.artist;
            if (o.contentIdentifier != null) contentIdentifier = o.contentIdentifier;
            if (o.duration != null) duration = o.duration;
            if (o.elapsedTime != null) elapsedTime = o.elapsedTime;
            if (o.elapsedTimeTimestamp != null) elapsedTimeTimestamp = o.elapsedTimeTimestamp;
            if (o.playbackRate != null) playbackRate = o.playbackRate;
        }
    }

    private static final class Item {
        String identifier = "";
        Meta metadata = new Meta();

        static Item parse(Proto.Reader r) throws IOException {
            Item it = new Item();
            while (r.next()) {
                switch (r.field()) {
                    case 1: it.identifier = r.string(); break;
                    case 2: it.metadata = Meta.parse(r.message()); break;
                    default: r.skip();
                }
            }
            return it;
        }
    }

    private static List<Item> parseItem(List<Item> into, Proto.Reader r) throws IOException {
        into.add(Item.parse(r));
        return into;
    }

    private static final class Path {
        String bundle = "";
        String clientName;
        String playerId = "";
        String playerName;

        static Path parse(Proto.Reader r) throws IOException {
            Path p = new Path();
            while (r.next()) {
                switch (r.field()) {
                    case 2: {
                        Proto.Reader c = r.message();
                        while (c.next()) {
                            if (c.field() == 2) p.bundle = c.string();
                            else if (c.field() == 7) p.clientName = c.string();
                            else c.skip();
                        }
                        break;
                    }
                    case 3: {
                        Proto.Reader pl = r.message();
                        while (pl.next()) {
                            if (pl.field() == 1) p.playerId = pl.string();
                            else if (pl.field() == 2) p.playerName = pl.string();
                            else pl.skip();
                        }
                        break;
                    }
                    default: r.skip();
                }
            }
            return p;
        }
    }

    /** NowPlayingInfo subset. */
    private static final class Info {
        String album, artist, title;
        Double duration, elapsedTime, playbackRate, timestamp;

        static Info parse(Proto.Reader r) throws IOException {
            Info i = new Info();
            while (r.next()) {
                switch (r.field()) {
                    case 1: i.album = r.string(); break;
                    case 2: i.artist = r.string(); break;
                    case 3: i.duration = r.doubleValue(); break;
                    case 4: i.elapsedTime = r.doubleValue(); break;
                    case 5: i.playbackRate = (double) r.floatValue(); break;
                    case 8: i.timestamp = r.doubleValue(); break;
                    case 9: i.title = r.string(); break;
                    default: r.skip();
                }
            }
            return i;
        }
    }

    private static final class Player {
        final String identifier;
        String displayName;
        Integer playbackState;   // null = never received
        byte[] supportedCommands;
        List<Item> items = new ArrayList<>();
        int location;
        Info info;

        Player(String identifier) { this.identifier = identifier; }

        Meta metadata() {
            return (location >= 0 && location < items.size()) ? items.get(location).metadata : null;
        }

        /** pyatv PlayerState.playback_state: null if idle. */
        Integer effectiveState() {
            if (playbackState == null) return null;
            if (playbackState == PS_PAUSED) return metadata() != null ? (Integer) PS_PAUSED : null;
            if (playbackState != PS_PLAYING) return playbackState;
            Double rate = rate();
            if (rate == null) return playbackState;
            if (rate == 0.0) return PS_PLAYING;
            if (rate == 1.0 || Math.abs(rate - 1.0) <= 1e-9) return PS_PLAYING;
            return PS_SEEKING;
        }

        Double rate() {
            Meta m = metadata();
            if (m != null && m.playbackRate != null) return m.playbackRate;
            return info != null ? info.playbackRate : null;
        }
    }

    private static final class Client {
        final String bundle;
        String displayName;
        Player activePlayer;
        final Map<String, Player> players = new HashMap<>();

        Client(String bundle) { this.bundle = bundle; }

        Player getPlayer(String id) {
            Player p = players.get(id);
            if (p == null) {
                p = new Player(id);
                players.put(id, p);
            }
            return p;
        }

        /** Null when the client has no usable player. */
        Player active() {
            if (activePlayer != null) return activePlayer;
            return players.get(DEFAULT_PLAYER_ID);
        }
    }

    private final Map<String, Client> clients = new HashMap<>();
    private Client activeClient;

    private Client client(String bundle) {
        Client c = clients.get(bundle);
        if (c == null) {
            c = new Client(bundle);
            clients.put(bundle, c);
        }
        return c;
    }

    /** Feed every incoming ProtocolMessage. Irrelevant types are ignored. */
    public synchronized void handle(byte[] protocolMessage) throws IOException {
        // First pass: find type (also validates the whole message), then locate the extension.
        int type = Mrp.typeOf(protocolMessage);
        int innerField = extFor(type);
        if (innerField == 0) return;
        Proto.Reader r = new Proto.Reader(protocolMessage);
        Proto.Reader body = null;
        while (r.next()) {
            if (r.field() == innerField) body = r.message();
        }
        if (body == null) body = new Proto.Reader(new byte[0]);
        switch (type) {
            case Mrp.SET_STATE_MESSAGE: onSetState(body); break;
            case Mrp.UPDATE_CONTENT_ITEM_MESSAGE: onUpdateContentItem(body); break;
            case Mrp.SET_NOW_PLAYING_CLIENT_MESSAGE: onSetClient(body); break;
            case Mrp.SET_NOW_PLAYING_PLAYER_MESSAGE: onSetPlayer(body); break;
            case Mrp.UPDATE_CLIENT_MESSAGE: onUpdateClient(body); break;
            case Mrp.REMOVE_CLIENT_MESSAGE: onRemoveClient(body); break;
            case Mrp.REMOVE_PLAYER_MESSAGE: onRemovePlayer(body); break;
            case Mrp.SET_DEFAULT_SUPPORTED_COMMANDS_MESSAGE: onDefaultCommands(body); break;
            default: break;
        }
    }

    private static int extFor(int type) {
        switch (type) {
            case Mrp.SET_STATE_MESSAGE: return Mrp.EXT_SET_STATE;
            case Mrp.UPDATE_CONTENT_ITEM_MESSAGE: return Mrp.EXT_UPDATE_CONTENT_ITEM;
            case Mrp.SET_NOW_PLAYING_CLIENT_MESSAGE: return Mrp.EXT_SET_NOW_PLAYING_CLIENT;
            case Mrp.SET_NOW_PLAYING_PLAYER_MESSAGE: return Mrp.EXT_SET_NOW_PLAYING_PLAYER;
            case Mrp.UPDATE_CLIENT_MESSAGE: return Mrp.EXT_UPDATE_CLIENT;
            case Mrp.REMOVE_CLIENT_MESSAGE: return Mrp.EXT_REMOVE_CLIENT;
            case Mrp.REMOVE_PLAYER_MESSAGE: return Mrp.EXT_REMOVE_PLAYER;
            case Mrp.SET_DEFAULT_SUPPORTED_COMMANDS_MESSAGE: return Mrp.EXT_SET_DEFAULT_SUPPORTED_COMMANDS;
            default: return 0;
        }
    }

    private void onSetState(Proto.Reader r) throws IOException {
        Info info = null;
        byte[] cmds = null;
        Integer state = null;
        Path path = new Path();
        boolean hasQueue = false;
        int location = 0;
        List<Item> items = new ArrayList<>();
        while (r.next()) {
            switch (r.field()) {
                case 1: info = Info.parse(r.message()); break;
                case 2: cmds = r.bytes(); break;
                case 3: {
                    hasQueue = true;
                    Proto.Reader q = r.message();
                    while (q.next()) {
                        if (q.field() == 1) location = q.int32();
                        else if (q.field() == 2) parseItem(items, q.message());
                        else q.skip();
                    }
                    break;
                }
                case 6: state = r.int32(); break;
                case 9: path = Path.parse(r.message()); break;
                default: r.skip();
            }
        }
        Client c = client(path.bundle);
        Player p = c.getPlayer(path.playerId);
        if (path.playerName != null) p.displayName = path.playerName;
        if (info != null) p.info = info;
        if (cmds != null) p.supportedCommands = cmds;
        if (state != null) p.playbackState = state;
        if (hasQueue) {
            p.items = items;
            p.location = location;
        }
    }

    private void onUpdateContentItem(Proto.Reader r) throws IOException {
        List<Item> updates = new ArrayList<>();
        Path path = new Path();
        while (r.next()) {
            switch (r.field()) {
                case 1: parseItem(updates, r.message()); break;
                case 2: path = Path.parse(r.message()); break;
                default: r.skip();
            }
        }
        Player p = client(path.bundle).getPlayer(path.playerId);
        for (Item u : updates) {
            for (Item existing : p.items) {
                if (existing.identifier.equals(u.identifier)) existing.metadata.merge(u.metadata);
            }
        }
    }

    /** Parses a NowPlayingClient embedded at the given field number of a message. */
    private static String[] parseClientAt(Proto.Reader r, int clientField) throws IOException {
        String bundle = "";
        String name = null;
        while (r.next()) {
            if (r.field() == clientField) {
                Proto.Reader c = r.message();
                while (c.next()) {
                    if (c.field() == 2) bundle = c.string();
                    else if (c.field() == 7) name = c.string();
                    else c.skip();
                }
            } else {
                r.skip();
            }
        }
        return new String[] {bundle, name};
    }

    private void onSetClient(Proto.Reader r) throws IOException {
        String[] c = parseClientAt(r, 1);
        Client cl = client(c[0]);
        if (c[1] != null && !c[1].isEmpty()) cl.displayName = c[1];
        activeClient = cl;
    }

    private void onUpdateClient(Proto.Reader r) throws IOException {
        String[] c = parseClientAt(r, 1);
        Client cl = client(c[0]);
        if (c[1] != null && !c[1].isEmpty()) cl.displayName = c[1];
    }

    private void onRemoveClient(Proto.Reader r) throws IOException {
        String[] c = parseClientAt(r, 1);
        Client removed = clients.remove(c[0]);
        if (removed != null && removed == activeClient) activeClient = null;
    }

    private Path parsePathAt(Proto.Reader r, int field) throws IOException {
        Path path = new Path();
        while (r.next()) {
            if (r.field() == field) path = Path.parse(r.message());
            else r.skip();
        }
        return path;
    }

    private void onSetPlayer(Proto.Reader r) throws IOException {
        Path path = parsePathAt(r, 1);
        Client c = client(path.bundle);
        Player p = c.getPlayer(path.playerId);
        if (path.playerName != null) p.displayName = path.playerName;
        c.activePlayer = p;
    }

    private void onRemovePlayer(Proto.Reader r) throws IOException {
        Path path = parsePathAt(r, 1);
        Client c = client(path.bundle);
        if (path.playerId.isEmpty()) return; // invalid player
        Player removed = c.players.remove(path.playerId);
        if (removed != null && c.activePlayer != null
                && c.activePlayer.identifier.equals(removed.identifier)) {
            c.activePlayer = null;
        }
    }

    private void onDefaultCommands(Proto.Reader r) throws IOException {
        Path path = new Path();
        while (r.next()) {
            if (r.field() == 9) path = Path.parse(r.message());
            else r.skip();
        }
        client(path.bundle); // commands themselves are not needed
    }

    public Snapshot snapshot() {
        return snapshot(System.currentTimeMillis());
    }

    synchronized Snapshot snapshot(long nowEpochMs) {
        Client c = activeClient;
        Player p = c != null ? c.active() : null;
        if (c == null || p == null) {
            return new Snapshot(false, 0, false, null, null, null, null,
                    c != null ? c.bundle : null, Double.NaN, Double.NaN, 0.0);
        }
        Meta m = p.metadata();
        Info info = p.info;
        Integer eff = p.effectiveState();
        boolean valid = p.playbackState != null || m != null || info != null;
        boolean playing = eff != null && eff == PS_PLAYING;

        String title = m != null ? m.title : null;
        String artist = m != null ? m.artist : null;
        String album = m != null ? m.album : null;
        String cid = m != null ? m.contentIdentifier : null;
        Double duration = m != null ? m.duration : null;
        Double elapsed = m != null ? m.elapsedTime : null;
        Double stamp = m != null ? m.elapsedTimeTimestamp : null;
        if (info != null) { // NowPlayingInfo as fallback when metadata lacks the field
            if (title == null) title = info.title;
            if (artist == null) artist = info.artist;
            if (album == null) album = info.album;
            if (duration == null) duration = info.duration;
            if (elapsed == null && stamp == null) {
                elapsed = info.elapsedTime;
                stamp = info.timestamp;
            }
        }
        Double rateObj = p.rate();
        // pyatv treats a missing rate as 0 (position frozen); while playing we assume 1.0 instead.
        double rate = rateObj != null ? rateObj : (playing ? 1.0 : 0.0);

        double dur = (duration == null || duration.isNaN()) ? Double.NaN : duration;
        double pos;
        if (stamp == null || stamp == 0.0) {
            // pyatv returns "unknown" without a reference timestamp; fall back to raw elapsedTime.
            pos = elapsed != null ? elapsed : Double.NaN;
        } else {
            double base = elapsed != null ? elapsed : 0.0;
            double nowCf = nowEpochMs / 1000.0 - CF_EPOCH_OFFSET_SEC;
            double diff = nowCf - stamp;
            pos = (playing && rate != 0.0) ? base + diff * rate : base;
        }
        return new Snapshot(valid, eff != null ? eff : 0, playing, title, artist, album, cid,
                c.bundle, dur, pos, rate);
    }
}

package app.taulu.tv.homepod;

import java.io.IOException;
import java.util.UUID;

/** MediaRemote Protocol (MRP) ProtocolMessage constants and builders (ported from pyatv). */
final class Mrp {
    private Mrp() {}

    // ProtocolMessage.Type
    static final int SEND_COMMAND_MESSAGE = 1;
    static final int GET_STATE_MESSAGE = 3;
    static final int SET_STATE_MESSAGE = 4;
    static final int DEVICE_INFO_MESSAGE = 15;
    static final int CLIENT_UPDATES_CONFIG_MESSAGE = 16;
    static final int GET_KEYBOARD_SESSION_MESSAGE = 24;
    static final int CRYPTO_PAIRING_MESSAGE = 34;
    static final int DEVICE_INFO_UPDATE_MESSAGE = 37;
    static final int SET_CONNECTION_STATE_MESSAGE = 38;
    static final int WAKE_DEVICE_MESSAGE = 41;
    static final int GENERIC_MESSAGE = 42;
    static final int SET_NOW_PLAYING_CLIENT_MESSAGE = 46;
    static final int SET_NOW_PLAYING_PLAYER_MESSAGE = 47;
    static final int REMOVE_CLIENT_MESSAGE = 53;
    static final int REMOVE_PLAYER_MESSAGE = 54;
    static final int UPDATE_CLIENT_MESSAGE = 55;
    static final int UPDATE_CONTENT_ITEM_MESSAGE = 56;
    static final int SET_DEFAULT_SUPPORTED_COMMANDS_MESSAGE = 72;

    // ProtocolMessage extension field numbers (inner message field numbers)
    static final int EXT_SET_STATE = 9;
    static final int EXT_DEVICE_INFO = 20;
    static final int EXT_CLIENT_UPDATES_CONFIG = 21;
    static final int EXT_SET_CONNECTION_STATE = 42;
    static final int EXT_SET_NOW_PLAYING_CLIENT = 50;
    static final int EXT_SET_NOW_PLAYING_PLAYER = 51;
    static final int EXT_REMOVE_CLIENT = 57;
    static final int EXT_REMOVE_PLAYER = 58;
    static final int EXT_UPDATE_CLIENT = 59;
    static final int EXT_UPDATE_CONTENT_ITEM = 60;
    static final int EXT_SET_DEFAULT_SUPPORTED_COMMANDS = 75;

    // ProtocolMessage plain fields
    private static final int F_TYPE = 1;
    private static final int F_ERROR_CODE = 4;
    private static final int F_UNIQUE_IDENTIFIER = 85;

    private static final String OS_BUILD = "18G82";

    private static Proto.Writer header(int type) {
        Proto.Writer w = new Proto.Writer();
        w.enumField(F_TYPE, type);
        w.enumField(F_ERROR_CODE, 0);
        return w;
    }

    private static byte[] finish(Proto.Writer w) {
        w.string(F_UNIQUE_IDENTIFIER, UUID.randomUUID().toString().toUpperCase(java.util.Locale.ROOT));
        return w.toByteArray();
    }

    static byte[] deviceInfo(String name, String uniqueIdentifier) {
        Proto.Writer info = new Proto.Writer();
        info.string(1, uniqueIdentifier);
        info.string(2, name);
        info.string(3, "iPhone");
        info.string(4, OS_BUILD);
        info.string(5, "com.apple.TVRemote");
        info.string(6, "344.28");
        info.int32(7, 1);
        info.varint(8, 108);
        info.bool(9, true);   // supportsSystemPairing
        info.bool(10, true);  // allowsPairing
        info.string(12, "com.apple.TVMusic");
        info.bool(13, true);  // supportsACL
        info.bool(14, true);  // supportsSharedQueue
        info.bool(15, true);  // supportsExtendedMotion
        info.varint(17, 2);   // sharedQueueVersion
        info.enumField(21, 1); // deviceClass iPhone
        info.varint(22, 1);   // logicalDeviceCount
        Proto.Writer w = header(DEVICE_INFO_MESSAGE);
        w.message(EXT_DEVICE_INFO, info);
        return finish(w);
    }

    static byte[] setConnectionState() {
        Proto.Writer w = header(SET_CONNECTION_STATE_MESSAGE);
        w.message(EXT_SET_CONNECTION_STATE, new Proto.Writer().enumField(1, 2)); // Connected
        return finish(w);
    }

    static byte[] clientUpdatesConfig() {
        Proto.Writer c = new Proto.Writer()
                .bool(1, true)   // artworkUpdates
                .bool(2, false)  // nowPlayingUpdates
                .bool(3, true)   // volumeUpdates
                .bool(4, true)   // keyboardUpdates
                .bool(5, true);  // outputDeviceUpdates
        Proto.Writer w = header(CLIENT_UPDATES_CONFIG_MESSAGE);
        w.message(EXT_CLIENT_UPDATES_CONFIG, c);
        return finish(w);
    }

    static byte[] getKeyboardSession() {
        return finish(header(GET_KEYBOARD_SESSION_MESSAGE));
    }

    /** Returns ProtocolMessage.type (0 if absent). */
    static int typeOf(byte[] protocolMessage) throws IOException {
        Proto.Reader r = new Proto.Reader(protocolMessage);
        int type = 0;
        while (r.next()) {
            if (r.field() == F_TYPE) type = r.int32();
        }
        return type;
    }
}

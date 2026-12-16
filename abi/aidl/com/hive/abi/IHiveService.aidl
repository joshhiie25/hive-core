package com.hive.abi;

import com.hive.abi.CellInfo;
import com.hive.abi.SystemInfo;

/**
 * Comb -> Hive. Binding needs the signature-level permission com.hive.permission.CLIENT,
 * so only apps signed with the same key can connect.
 *
 * Launching a game is NOT done here: Android does not let a background service open an
 * Activity, so Comb starts Hive's GameActivity itself (see "Lanzar un juego" in the
 * hive-abi README).
 *
 * checkUpdates / installCell / rollbackCell block until done (network and disk), so call them
 * from a background thread. shortcut: no progress events yet; add an IHiveCallback when the UI needs them.
 */
interface IHiveService {
    const int API_VERSION = 5;

    // Result codes of checkUpdates / installCell / rollbackCell.
    const int OK = 0;
    const int ERR_NETWORK = 1;      // server unreachable or not configured
    const int ERR_SIGNATURE = 2;    // index signature invalid: nothing from the server was trusted
    const int ERR_INTEGRITY = 3;    // a hash or size did not match what the signed index promised
    const int ERR_UNSUPPORTED = 4;  // unknown cell/version, or wrong ABI/platform/Android version
    const int ERR_NO_PREVIOUS = 5;  // rollback with no older good version installed
    const int ERR_STALE = 6;        // the server offered an index older than one Hive already accepted (replayed or rolled back)

    int getApiVersion();

    // Catalog: company -> system -> cell. Lists every system of the last verified index; one is playable only when an installed cell serves it (see listCells).
    List<SystemInfo> listSystems();
    List<CellInfo> listCells();

    /** Fetches and verifies the signed index; listCells() then reports availableVersion. */
    int checkUpdates();

    /** Downloads, verifies and activates [version] of a cell (null = the stable channel). */
    int installCell(String id, @nullable String version);

    /**
     * Makes an already installed [version] the active one, without rejecting or deleting anything: the one left stays installed
     * and can be activated again. ERR_UNSUPPORTED if that version is not installed (install it first with installCell).
     */
    int activateVersion(String id, String version);

    /** Marks the active version bad and goes back to the previous good one. */
    int rollbackCell(String id);

    /**
     * The options the active version of a cell declares, with their current values: a JSON array of the manifest's
     * option objects, each with an extra "value". "[]" if there are none or the cell is not installed. (JSON and not a
     * parcelable so a new kind of option needs no AIDL change.)
     */
    String getCellOptions(String id);

    /** Stores [value] for [key] of the cell; ERR_UNSUPPORTED if the active version declares no such option or the value is not valid for it. */
    int setCellOption(String id, String key, String value);
}

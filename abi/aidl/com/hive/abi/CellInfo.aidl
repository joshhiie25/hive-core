package com.hive.abi;

parcelable CellInfo {
    String id;
    String name;
    String[] systems;
    @nullable String activeVersion;  // null = not installed
    String[] installedVersions;      // still on disk, so rollback can go back to them
    boolean healthy;                 // false = the only installed version crashed and there is nothing to fall back to
    @nullable String availableVersion; // stable version of the last verified index, if newer/different and not rejected
    String[] availableVersions;      // every version the last verified index offers, newest first (empty without an index)
    String[] badVersions;            // rolled back by the user or after a crash; never offered again
}

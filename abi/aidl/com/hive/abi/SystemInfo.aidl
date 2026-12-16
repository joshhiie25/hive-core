package com.hive.abi;

parcelable SystemInfo {
    String id;               // "gba"
    String name;             // "Game Boy Advance"
    String company;          // company id, e.g. "nintendo"
    String companyName;      // "Nintendo"
    String[] romExtensions;  // ".gba"
    @nullable String defaultCellId;
}

package one.meshcore.room

fun advancedRoomSyncTimestamp(current: Long, incoming: Long?): Long =
    if (incoming != null && incoming > current) incoming else current

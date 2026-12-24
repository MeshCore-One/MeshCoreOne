package one.meshcore.transport

private val DEFINITIVE_BOND_GATT_STATUSES = setOf(5, 15, 137)

fun isDefinitiveBondGattStatus(status: Int): Boolean = status in DEFINITIVE_BOND_GATT_STATUSES

fun classifyGattConnectFailure(status: Int): BondLostException? = if (isDefinitiveBondGattStatus(status)) {
    BondLostException("connect failed with definitive-bond GATT status $status")
} else {
    null
}

fun dropReasonForGattStatus(status: Int?): LinkDropReason = if (status != null && isDefinitiveBondGattStatus(status)) {
    LinkDropReason.BOND_LOST
} else {
    LinkDropReason.CONNECTION_LOST
}

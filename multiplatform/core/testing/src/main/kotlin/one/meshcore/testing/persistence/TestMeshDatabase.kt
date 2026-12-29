package one.meshcore.testing.persistence

import one.meshcore.backup.DeviceDto
import one.meshcore.connection.RadioEndpoint
import one.meshcore.model.Uuid
import one.meshcore.testing.testDeviceDto

fun seedDevice(radioID: Uuid, publicKey: ByteArray, endpoints: List<RadioEndpoint>): DeviceDto = testDeviceDto(
    radioID = radioID,
    publicKey = publicKey,
    nodeName = "seed",
    firmwareVersion = 0,
    firmwareVersionString = "",
    manufacturerName = "",
    buildDate = "",
    maxContacts = 0,
    maxChannels = 0,
    frequency = 0,
    bandwidth = 0,
    spreadingFactor = 0,
    codingRate = 0,
    txPower = 0,
    maxTxPower = 0,
    endpoints = endpoints,
)

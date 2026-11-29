package io.github.hypercar.iap2

/** #171. The generic TOYOTA identification alone does not identify a Wildlander. */
internal object ToyotaLibraryIdentity {
    private const val MODEL = "CAR MULTIMEDIA"
    private const val MANUFACTURER = "Shenzhen Hangsheng Electronics Co., Ltd"

    fun isWildlander(name: String?): Boolean =
        name.equals("WILDLANDER", true) || name.equals("威兰达", true)

    fun valid(peer: Iap2Messages.Identification): Boolean =
        peer.completeIdentification && peer.validMessageLists && peer.consistentIdentityFields

    fun confirms(peer: Iap2Messages.Identification, bluetoothName: String? = null): Boolean =
        valid(peer) && (isWildlander(peer.name) || isWildlander(bluetoothName) && peer.name.equals("TOYOTA", true)) &&
            peer.model.equals(MODEL, true) && peer.manufacturer.equals(MANUFACTURER, true)

    fun conflicts(peer: Iap2Messages.Identification): Boolean =
        peer.name?.let { !isWildlander(it) && !it.equals("TOYOTA", true) } == true ||
            peer.model?.equals(MODEL, true) == false || peer.manufacturer?.equals(MANUFACTURER, true) == false
}

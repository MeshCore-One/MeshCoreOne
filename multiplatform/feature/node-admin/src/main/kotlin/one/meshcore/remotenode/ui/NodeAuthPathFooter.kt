package one.meshcore.remotenode.ui

enum class SignInPathMessage {
    NO_ROUTE,
    FLOOD,
    PATH,
    PATH_KEPT,
}

data class SignInPathFooter(
    val message: SignInPathMessage,
    val showsSavedHops: Boolean,
    val showsNoRouteLabel: Boolean,
    val showsFloodRoutingOn: Boolean,
    val canChangeFloodRouting: Boolean,
)

fun signInPathFooter(
    hasStoredRoute: Boolean,
    floodRouting: Boolean,
    fallbackEnabled: Boolean,
    isAuthenticating: Boolean,
): SignInPathFooter {
    if (!hasStoredRoute) {
        return SignInPathFooter(
            message = SignInPathMessage.NO_ROUTE,
            showsSavedHops = false,
            showsNoRouteLabel = true,
            showsFloodRoutingOn = floodRouting,
            canChangeFloodRouting = false,
        )
    }
    val canChangeFloodRouting = !isAuthenticating
    if (floodRouting) {
        return SignInPathFooter(
            message = SignInPathMessage.FLOOD,
            showsSavedHops = false,
            showsNoRouteLabel = false,
            showsFloodRoutingOn = true,
            canChangeFloodRouting = canChangeFloodRouting,
        )
    }
    return SignInPathFooter(
        message = if (fallbackEnabled) SignInPathMessage.PATH else SignInPathMessage.PATH_KEPT,
        showsSavedHops = true,
        showsNoRouteLabel = false,
        showsFloodRoutingOn = false,
        canChangeFloodRouting = canChangeFloodRouting,
    )
}

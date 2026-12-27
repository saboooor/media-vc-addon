package ca.saboor.discs.settings

data class LightMotion(
    val ripple: Boolean = false,
    val chase: Boolean = false,
    val rippleSpeed: Double = 1.0,
    val chaseSpeed: Double = 1.0
) {
    fun validate() {
        require(rippleSpeed in 0.25..4.0 && chaseSpeed in 0.25..4.0)
    }

    companion object { val DEFAULT = LightMotion() }
}

package ca.saboor.discs.utils

private val mediaUrl = Regex("""(?i)(?:https?://|/fetch-[^\s?]+\?u=)[^\s<>]+""")
private val privateHeader = Regex(
    """(?i)\b(authorization|cookie|set-cookie|x-emby-token|x-mediabrowser-token)[ \t]*:[^\r\n]*"""
)
private val bearer = Regex("""(?i)Bearer\s+[^\s,;]+""")
private val credential = Regex(
    """(?i)(access_token|refresh_token|id_token|client_secret|device_code|password|authorization|po_token|visitor_data|api_key|token)["']?\s*[:=]\s*(?:"[^"]*"|'[^']*'|[^\s,;]+)"""
)
private val lineBreak = Regex("""[\r\n\t]+""")

/** Log only bounded, single-line details from media providers or external processes. */
internal fun cleanPlaybackDetail(text: String): String = text
    .replace(mediaUrl, "[URL redacted]")
    .replace(privateHeader, "$1: [redacted]")
    .replace(bearer, "Bearer [redacted]")
    .replace(credential, "$1=[redacted]")
    .replace(lineBreak, " ").take(800)

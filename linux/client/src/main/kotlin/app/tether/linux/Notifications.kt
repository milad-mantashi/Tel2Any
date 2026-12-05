package app.tether.linux

/** Sends desktop notifications without invoking a shell; missing notification services are harmless. */
internal fun notifyDesktop(title: String, body: String) {
    runCatching { ProcessBuilder("notify-send", "--app-name=Tether", title, body).start() }
}

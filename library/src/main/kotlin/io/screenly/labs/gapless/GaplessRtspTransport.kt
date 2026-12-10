package io.screenly.labs.gapless

/** How the video of an RTSP stream travels from the server to the player. */
public enum class GaplessRtspTransport {
    /**
     * Over UDP, the RTSP default. Right for a camera on the same network. If no video arrives,
     * which is usual when a router or firewall sits between the two, the player gives up after
     * about eight seconds and connects again over TCP, so the stream starts that much later.
     */
    Udp,

    /**
     * Over TCP, inside the RTSP connection itself. Starts without the wait wherever UDP doesn't
     * get through, such as a stream on the internet, at the cost of a little more delay on a
     * network that drops packets.
     */
    Tcp,
}

//! Traffic class for CarPlay media sockets.

use std::{io, mem, net::SocketAddr, os::fd::{AsRawFd, RawFd}};
use tokio::net::{TcpStream, UdpSocket};

const MEDIA_DSCP: u8 = 32;
const VOICE_DSCP: u8 = 48;

fn traffic_class_option(address: SocketAddr) -> (libc::c_int, libc::c_int) {
    if address.ip().to_canonical().is_ipv4() {
        (libc::IPPROTO_IP, libc::IP_TOS)
    } else {
        (libc::IPPROTO_IPV6, libc::IPV6_TCLASS)
    }
}

fn read_traffic_class(fd: RawFd, (level, option): (libc::c_int, libc::c_int)) -> io::Result<libc::c_int> {
    let mut value: libc::c_int = 0;
    let mut length = mem::size_of_val(&value) as libc::socklen_t;
    let status = unsafe {
        libc::getsockopt(fd, level, option, (&mut value as *mut libc::c_int).cast(), &mut length)
    };
    if status == 0 { Ok(value) } else { Err(io::Error::last_os_error()) }
}

pub(crate) fn configure_cs4(socket: &TcpStream) -> io::Result<libc::c_int> {
    configure(socket.as_raw_fd(), traffic_class_option(socket.peer_addr()?), MEDIA_DSCP)
}

fn configure(fd: RawFd, options: (libc::c_int, libc::c_int), dscp: u8) -> io::Result<libc::c_int> {
    let (level, option) = options;
    let value = (libc::c_int::from(dscp) << 2) | (read_traffic_class(fd, options)? & 0b11);
    let status = unsafe {
        libc::setsockopt(fd, level, option, (&value as *const libc::c_int).cast(),
            mem::size_of_val(&value) as libc::socklen_t)
    };
    if status != 0 { return Err(io::Error::last_os_error()); }
    read_traffic_class(fd, options)
}

fn udp_options(socket: &UdpSocket) -> io::Result<(libc::c_int, libc::c_int)> {
    socket.peer_addr().or_else(|_| socket.local_addr()).map(traffic_class_option)
}

fn configure_udp(socket: &UdpSocket, dscp: u8) -> io::Result<libc::c_int> {
    configure(socket.as_raw_fd(), udp_options(socket)?, dscp)
}

pub(crate) fn configure_audio(socket: &UdpSocket, role: &str, realtime_voice: bool, rtsp: u64, stream_id: i64) {
    let dscp = if realtime_voice { VOICE_DSCP } else { MEDIA_DSCP };
    let prefix = format!("AUDIO-QOS: RTSP#{rtsp} streamConnectionID={stream_id} socket={role} requested_dscp={dscp}");
    log_configuration(&prefix, configure_udp(socket, dscp));
}

pub(crate) fn configure_timing(socket: &std::net::UdpSocket, local: SocketAddr, rtsp: u64) {
    let prefix = format!("AUDIO-QOS: RTSP#{rtsp} socket=timing_udp localPort={} requested_dscp={VOICE_DSCP}", local.port());
    log_configuration(&prefix, configure(socket.as_raw_fd(), traffic_class_option(local), VOICE_DSCP));
}

#[cfg(test)]
pub(crate) fn timing_dscp(socket: &std::net::UdpSocket) -> io::Result<libc::c_int> {
    let options = traffic_class_option(socket.local_addr()?);
    read_traffic_class(socket.as_raw_fd(), options).map(|value| value >> 2)
}

fn log_configuration(prefix: &str, result: io::Result<libc::c_int>) {
    match result {
        Ok(actual) => crate::emit_log(&format!("{prefix} readback_dscp={} traffic_class=0x{actual:02x}", actual >> 2)),
        Err(error) => crate::emit_log(&format!("{prefix} error={error}")),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use tokio::net::{TcpListener, TcpStream};

    fn read_udp_traffic_class(socket: &UdpSocket) -> io::Result<libc::c_int> {
        read_traffic_class(socket.as_raw_fd(), udp_options(socket)?)
    }

    #[tokio::test]
    async fn audio_qos_marks_connected_data_and_unconnected_control_without_touching_other_sockets() {
        use tokio::net::UdpSocket;
        for address in ["127.0.0.1:0", "[::1]:0"] {
            let data = UdpSocket::bind(address).await.unwrap();
            let control = UdpSocket::bind(address).await.unwrap();
            let unrelated = UdpSocket::bind(address).await.unwrap();
            data.connect(unrelated.local_addr().unwrap()).await.unwrap();
            assert_eq!(configure_udp(&data, 32).unwrap() >> 2, 32);
            assert_eq!(configure_udp(&control, 48).unwrap() >> 2, 48);
            assert_eq!(read_udp_traffic_class(&unrelated).unwrap() >> 2, 0);
        }
    }

    #[tokio::test]
    async fn cs4_is_applied_and_read_back_only_on_the_selected_ipv4_and_ipv6_video_socket() {
        for address in ["127.0.0.1:0", "[::1]:0"] {
            let listener = TcpListener::bind(address).await.unwrap();
            let address = listener.local_addr().unwrap();
            let baseline = TcpStream::connect(address).await.unwrap();
            let (_baseline_peer, _) = listener.accept().await.unwrap();
            let video = TcpStream::connect(address).await.unwrap();
            let (_video_peer, _) = listener.accept().await.unwrap();
            let read = |socket: &TcpStream| read_traffic_class(socket.as_raw_fd(), traffic_class_option(address)).unwrap() >> 2;
            assert_eq!(read(&baseline), 0);
            assert_eq!(configure_cs4(&video).unwrap() >> 2, 32);
            assert_eq!(read(&video), 32);
            assert_eq!(read(&baseline), 0);
        }
    }
}

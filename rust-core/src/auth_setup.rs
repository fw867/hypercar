//! BMW box MFi-SAP client exchange. SAP keys never replace HomeKit control/video keys.
//! Wire format cross-checked against CatPlay auth_setup.rs and xiap2 firmware.
use crate::{crypto::{X25519KeyPair, Aes128CtrStream}, emit_auth_log, rtsp::RtspChannel};
use sha1::{Digest, Sha1};
use std::{sync::Arc, time::{Duration, Instant}};

struct SapProof<'a> {
    certificate: &'a [u8],
    transcript: [u8; 64],
    signature: Vec<u8>,
}

fn decode<'a>(key: &X25519KeyPair, body: &'a [u8]) -> Result<SapProof<'a>, String> {
    if body.len() < 40 || body.len() > 131072 { return Err("invalid SAP response size".into()); }
    let peer: [u8;32] = body[..32].try_into().unwrap();
    let cert_len = u32::from_be_bytes(body[32..36].try_into().unwrap()) as usize;
    let sig_offset = 36usize.checked_add(cert_len).filter(|n| *n <= body.len()-4)
        .ok_or("invalid SAP certificate length")?;
    let sig_len = u32::from_be_bytes(body[sig_offset..sig_offset+4].try_into().unwrap()) as usize;
    if cert_len == 0 || cert_len > 65536 || sig_len == 0 || sig_len > 8192 || sig_offset + 4 + sig_len != body.len() {
        return Err("invalid SAP signature envelope".into());
    }
    let shared = key.shared(&peer);
    if shared == [0;32] { return Err("invalid SAP peer public key".into()); }
    let derive = |salt: &[u8]| -> [u8;16] {
        let mut hash = Sha1::new(); hash.update(salt); hash.update(shared);
        hash.finalize()[..16].try_into().unwrap()
    };
    let mut signature = body[sig_offset+4..].to_vec();
    Aes128CtrStream::new(&derive(b"AES-KEY"), &derive(b"AES-IV")).apply_keystream(&mut signature);
    let mut transcript = [0; 64];
    transcript[..32].copy_from_slice(&peer);
    transcript[32..].copy_from_slice(&key.public);
    Ok(SapProof { certificate: &body[36..sig_offset], transcript, signature })
}

pub async fn run(channel: &Arc<RtspChannel>) -> Result<(), String> {
    run_with_policy(channel, false).await
}

/// Missing SAP is tolerated only after an authenticated pair-verify, never on 400/403.
pub async fn run_with_policy(channel: &Arc<RtspChannel>, pairing_authenticated: bool) -> Result<(), String> {
    let key = X25519KeyPair::generate();
    let mut request = vec![1]; request.extend_from_slice(&key.public);
    let started = Instant::now();
    emit_auth_log("AUTH-SETUP: start version=1 request=33B (fresh ephemeral key)");
    let reply = channel.request("POST", "/auth-setup", &request, "application/octet-stream", &[], Duration::from_secs(10))
        .await.map_err(|e| format!("auth-setup transport: {e}"))?;
    if pairing_authenticated && matches!(reply.status(), 404 | 501) {
        emit_auth_log(&format!("AUTH-SETUP: endpoint absent status={}; authenticated pairing retained", reply.status()));
        return Ok(());
    }
    if reply.status() != 200 { return Err(format!("auth-setup rejected status={}", reply.status())); }
    let proof = decode(&key, &reply.body).map_err(|e| {
        emit_auth_log(&format!("AUTH-SETUP: RTSP#{} stage=response_envelope result=rejected responseBytes={} elapsedMs={} reason={e}",
            channel.trace_id(), reply.body.len(), started.elapsed().as_millis()));
        format!("auth-setup: {e}")
    })?;
    emit_auth_log(&format!("AUTH-SETUP: RTSP#{} stage=response_envelope result=decoded certificateBytes={} signatureBytes={} transcriptBytes={} elapsedMs={}",
        channel.trace_id(), proof.certificate.len(), proof.signature.len(), proof.transcript.len(), started.elapsed().as_millis()));
    let verified = crate::verify_mfi_sap(proof.certificate, &proof.transcript, &proof.signature);
    if verified.is_none() {
        emit_auth_log(&format!("AUTH-SETUP: RTSP#{} stage=jni_callback result=unavailable elapsedMs={}",
            channel.trace_id(), started.elapsed().as_millis()));
    }
    if verified != Some(true) { return Err("auth-setup: MFi certificate or session signature rejected".into()); }
    emit_auth_log(&format!("AUTH-SETUP: verified certificate and current exchange elapsed={}ms", started.elapsed().as_millis()));
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    #[tokio::test]
    async fn missing_sap_endpoint_requires_pairing_and_never_hides_rejection() {
        use tokio::{net::{TcpListener,TcpStream},io::{AsyncReadExt,AsyncWriteExt}};
        for authenticated in [false,true] {
            for status in [200,400,403,404,501] {
                let listener=TcpListener::bind("127.0.0.1:0").await.unwrap();
                let socket=TcpStream::connect(listener.local_addr().unwrap()).await.unwrap();
                let (mut peer,_)=listener.accept().await.unwrap();let (r,w)=socket.into_split();
                let (channel,_)=RtspChannel::spawn(r,w,None);
                let exchange=tokio::spawn(async move {run_with_policy(&channel,authenticated).await});
                let mut buffer=Vec::new();let mut chunk=[0;4096];
                let request=loop {
                    let n=peer.read(&mut chunk).await.unwrap();assert!(n>0);buffer.extend_from_slice(&chunk[..n]);
                    if let Some(request)=crate::rtsp::parse_rtsp_messages(&mut buffer).unwrap().pop() {break request;}
                };
                assert_eq!(request.first_line,"POST /auth-setup RTSP/1.0");
                assert_eq!(request.body.len(),33);
                let mut body = Vec::new();
                if status == 200 {
                    body.extend(X25519KeyPair::generate().public);
                    body.extend(3u32.to_be_bytes());
                    body.extend([1, 2, 3]);
                    body.extend(64u32.to_be_bytes());
                    body.extend([0x37; 64]);
                }
                peer.write_all(format!("RTSP/1.0 {status} Reply\r\nCSeq: {}\r\nContent-Length: {}\r\n\r\n",
                    request.cseq().unwrap(), body.len()).as_bytes()).await.unwrap();
                peer.write_all(&body).await.unwrap();
                assert_eq!(exchange.await.unwrap().is_ok(),authenticated && matches!(status,404|501));
            }
        }
    }

    #[test]
    fn sap_roundtrip_and_invalid_envelopes() {
        let client = X25519KeyPair::generate(); let server = X25519KeyPair::generate();
        let shared = server.shared(&client.public);
        let derive = |salt: &[u8]| -> [u8;16] { let mut h=Sha1::new(); h.update(salt);h.update(shared);h.finalize()[..16].try_into().unwrap() };
        let signature=vec![0x37;64]; let mut encrypted=signature.clone();
        Aes128CtrStream::new(&derive(b"AES-KEY"), &derive(b"AES-IV")).apply_keystream(&mut encrypted);
        let mut body=server.public.to_vec();body.extend(3u32.to_be_bytes());body.extend([1,2,3]);body.extend(64u32.to_be_bytes());body.extend(encrypted);
        let proof = decode(&client, &body).unwrap();
        assert_eq!(proof.certificate, [1, 2, 3]);
        assert_eq!(proof.signature, signature);
        assert_eq!(proof.transcript[..32], server.public);
        assert_eq!(proof.transcript[32..], client.public);
        for n in 0..body.len() { assert!(decode(&client,&body[..n]).is_err()); }
        let mut extra=body.clone(); extra.push(0);assert!(decode(&client,&extra).is_err());
        body[..32].fill(0);assert!(decode(&client,&body).is_err());
    }
}

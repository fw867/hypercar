//! AirPlay 配对客户端（cardeck `PairingClients.kt` 的 Rust 移植）：
//! `/pair-setup`（SRP 交换长期 ed25519 公钥）与 `/pair-verify`（每次会话的
//! 临时 X25519 + 长期签名，派生控制通道 ChaCha20 密钥）。
//!
//! 传输抽象为 `TlvTransport`：真实实现走 RTSP POST（请求体/应答体都是 TLV8），
//! 测试用 mock 接收端直连。所有 HKDF 标签串、nonce 标签（"PS-Msg05"/"PV-Msg02"
//! 等）与消息流逐字对齐 PairingClients.kt——**一个字都不能差**，接收端按
//! 完全相同的字符串派生密钥。
//!
//! pair-setup 消息流（M1..M6）：
//!  - M1 → M2：Method=None + State=1 请求 SRP 参数（salt、B）
//!  - M3 → M4：State=3 + 公钥 A + 证明 M1；M4 回服务器证明 HAMK（互验）
//!  - M5 → M6：State=5 + ChaCha 信封（nonce "PS-Msg05"）提交控制器长期公钥；
//!    M6 信封（nonce "PS-Msg06"）里是接收端长期公钥 + 签名
//!
//! pair-verify 消息流（M1..M4）：
//!  - M1 → M2：State=1 + 临时 X25519 公钥；M2 回接收端临时公钥 + 信封（"PV-Msg02"）
//!  - M3 → M4：State=3 + 信封（"PV-Msg03"）提交控制器签名；完成后派生控制密钥

use std::fs;
use std::io;

use crate::crypto::{self, Ed25519KeyPair, X25519KeyPair};
use crate::srp6a::Srp6aClient;
use crate::tlv8::{self, Item};

const HEX_CHARS: &[u8; 16] = b"0123456789abcdef";

/// 手机（控制器）长期身份：ed25519 密钥对 + 配对 ID，首次使用时生成并落盘。
#[derive(Debug, Clone)]
pub struct ControllerIdentity {
    pub pairing_id: String,
    pub private_key: [u8; 32],
    pub public_key: [u8; 32],
}

impl ControllerIdentity {
    /// 从文件加载身份；不存在则生成新 ed25519 密钥对与 UUID 配对 ID 并落盘。
    /// 文件格式：一行 `pairing_id 空格 hex私钥`（64 个 hex 字符）。
    pub fn load_or_create(path: &std::path::Path) -> std::io::Result<Self> {
        match fs::read_to_string(path) {
            Ok(text) => {
                let line = text.lines().next().unwrap_or("").trim();
                let mut parts = line.split_whitespace();
                let pairing_id = parts
                    .next()
                    .ok_or_else(|| {
                        io::Error::new(io::ErrorKind::InvalidData, "身份文件缺少 pairing_id")
                    })?
                    .to_string();
                let hex = parts.next().ok_or_else(|| {
                    io::Error::new(io::ErrorKind::InvalidData, "身份文件缺少私钥 hex")
                })?;
                let raw = hex_to_bytes(hex).ok_or_else(|| {
                    io::Error::new(io::ErrorKind::InvalidData, "身份文件私钥 hex 非法")
                })?;
                let private_key: [u8; 32] = raw.try_into().map_err(|raw: Vec<u8>| {
                    io::Error::new(
                        io::ErrorKind::InvalidData,
                        format!("身份文件私钥长度必须 32 字节（当前 {}）", raw.len()),
                    )
                })?;
                let public_key = Ed25519KeyPair::public_key(&private_key);
                Ok(ControllerIdentity {
                    pairing_id,
                    private_key,
                    public_key,
                })
            }
            Err(error) if error.kind() == io::ErrorKind::NotFound => {
                let pair = Ed25519KeyPair::generate();
                let pairing_id = uuid::Uuid::new_v4().to_string();
                if let Some(parent) = path.parent() {
                    if !parent.as_os_str().is_empty() {
                        fs::create_dir_all(parent)?;
                    }
                }
                let content = format!("{} {}\n", pairing_id, bytes_to_hex(&pair.private));
                fs::write(path, content)?;
                Ok(ControllerIdentity {
                    pairing_id,
                    private_key: pair.private,
                    public_key: pair.public,
                })
            }
            Err(error) => Err(error),
        }
    }
}

/// TLV8 请求/应答传输抽象：真实实现走 RTSP POST，测试用 mock 接收端直连。
pub trait TlvTransport {
    /// 发送一个 TLV8 请求体，返回接收端的 TLV8 应答体。
    fn exchange(&mut self, path: &str, body: &[u8]) -> Result<Vec<u8>, String>;
}

/// AirPlay `/pair-setup` 客户端（M1/M3/M5）：固定码 SRP-6a
/// （"Pair-Setup"/"3939"）之后在加密信封里交换长期 ed25519 公钥。
pub struct PairSetupClient;

pub(crate) struct SetupReceiver {
    pub key: [u8; 32],
    identifier: Vec<u8>,
}

impl SetupReceiver {
    /// A receiver can rotate its key during setup. Bind the fresh M2 to the signed M6,
    /// never to the rejected transcript from the retired connection.
    pub(crate) fn verify<T: TlvTransport>(&self, identity: &ControllerIdentity, transport: &mut T,
        log: &dyn Fn(&str)) -> Result<ControlKeys, String> {
        PairVerifyClient::exchange(identity, transport, Some(&self.key), Some(&self.identifier), log, |_| {})
    }
}

// R14G17 PairingUtils sends Error, RetryDelay, State in that order. Parse
// only a complete error response; decode() deliberately tolerates truncated
// tails and duplicate tags and cannot safely authorize another setup attempt.
pub(crate) fn setup_retry_delay(mut reply: &[u8]) -> Option<(u8, std::time::Duration)> {
    let (mut state, mut code, mut seconds) = (false, None, None);
    while !reply.is_empty() {
        let &[tag, len, ref rest @ ..] = reply else { return None };
        let (value, tail) = rest.split_at_checked(usize::from(len))?;
        match (tag, value) {
            (tlv8::TYPE_STATE, [2]) if !state => state = true,
            (tlv8::TYPE_ERROR, [error @ (3 | 6 | 7)]) if code.is_none() => code = Some(*error),
            (tlv8::TYPE_RETRY_DELAY, bytes) if seconds.is_none() && matches!(len, 1 | 2 | 4 | 8) => {
                let mut le = [0; 8];
                le[..bytes.len()].copy_from_slice(bytes);
                seconds = Some(u64::from_le_bytes(le));
            }
            _ => return None,
        }
        reply = tail;
    }
    // Bound the extra wait to one pairing transaction timeout. A longer
    // receiver delay must never be clamped into an early retry.
    let delay = seconds.unwrap_or(5);
    if !state || !(1..=10).contains(&delay) { return None; }
    Some((code?, std::time::Duration::from_secs(delay)))
}

impl PairSetupClient {
    /// 完整 M1..M6，返回经签名验证的接收端标识和长期公钥。
    pub(crate) fn run<T: TlvTransport>(
        identity: &ControllerIdentity,
        transport: &mut T,
        log: &dyn Fn(&str),
    ) -> Result<SetupReceiver, String> {
        let reply = transport.exchange("/pair-setup", &Self::initial_request())?;
        Self::finish(identity, transport, log, &reply)
    }

    pub(crate) fn initial_request() -> Vec<u8> {
        // M1: 请求 SRP 参数（Method=None + State=1，对照 catplay PairSetup::start）
        tlv8::encode(&[
            Item {
                t: tlv8::TYPE_METHOD,
                v: vec![0],
            },
            Item {
                t: tlv8::TYPE_STATE,
                v: vec![1],
            },
        ])
    }

    pub(crate) fn finish<T: TlvTransport>(
        identity: &ControllerIdentity,
        transport: &mut T,
        log: &dyn Fn(&str),
        reply: &[u8],
    ) -> Result<SetupReceiver, String> {
        let m2 = tlv8::decode(reply);
        validate_pair_reply("pair-setup", &m2, 2)?;
        let salt = m2
            .get(&tlv8::TYPE_SALT)
            .ok_or_else(|| "pair-setup M2 缺少 salt".to_string())?;
        let server_public = m2
            .get(&tlv8::TYPE_PUBLIC_KEY)
            .ok_or_else(|| "pair-setup M2 缺少 publicKey".to_string())?;
        log(&format!(
            "pair-setup: M2 收到 SRP 参数 salt={}B B={}B",
            salt.len(),
            server_public.len()
        ));

        // M3: 客户端公钥 A + 证明 M1
        let srp = Srp6aClient::start(salt, server_public)?;
        let client_proof = srp
            .client_proof()
            .ok_or_else(|| "pair-setup: SRP B 非法".to_string())?;
        let request = tlv8::encode(&[
            Item {
                t: tlv8::TYPE_STATE,
                v: vec![3],
            },
            Item {
                t: tlv8::TYPE_PUBLIC_KEY,
                v: srp.public_key_a.clone(),
            },
            Item {
                t: tlv8::TYPE_PROOF,
                v: client_proof,
            },
        ]);
        let m4 = tlv8::decode(&transport.exchange("/pair-setup", &request)?);
        validate_pair_reply("pair-setup", &m4, 4)?;
        let server_proof = m4
            .get(&tlv8::TYPE_PROOF)
            .ok_or_else(|| "pair-setup M4 缺少 proof".to_string())?;
        if !srp.server_proof_valid(server_proof) {
            return Err("pair-setup: 服务器证明校验失败".to_string());
        }
        let session_key = srp
            .session_key
            .as_ref()
            .ok_or_else(|| "pair-setup: 会话密钥缺失".to_string())?;
        log("pair-setup: M4 SRP 互验通过");

        // M5: 加密信封提交长期公钥（信封密钥与签名密钥都从 SRP 会话密钥 HKDF 派生）
        let encryption_key = crypto::hkdf_sha512(
            session_key,
            b"Pair-Setup-Encrypt-Salt",
            b"Pair-Setup-Encrypt-Info",
            32,
        );
        let controller_sign_key = crypto::hkdf_sha512(
            session_key,
            b"Pair-Setup-Controller-Sign-Salt",
            b"Pair-Setup-Controller-Sign-Info",
            32,
        );
        let identifier_bytes = identity.pairing_id.as_bytes();
        let mut signed = Vec::with_capacity(
            controller_sign_key.len() + identifier_bytes.len() + identity.public_key.len(),
        );
        signed.extend_from_slice(&controller_sign_key);
        signed.extend_from_slice(identifier_bytes);
        signed.extend_from_slice(&identity.public_key);
        let signature = Ed25519KeyPair::from_private_bytes(identity.private_key).sign(&signed);
        let sub = tlv8::encode(&[
            Item {
                t: tlv8::TYPE_IDENTIFIER,
                v: identifier_bytes.to_vec(),
            },
            Item {
                t: tlv8::TYPE_PUBLIC_KEY,
                v: identity.public_key.to_vec(),
            },
            Item {
                t: tlv8::TYPE_SIGNATURE,
                v: signature.to_vec(),
            },
        ]);
        let request = tlv8::encode(&[
            Item {
                t: tlv8::TYPE_STATE,
                v: vec![5],
            },
            Item {
                t: tlv8::TYPE_ENCRYPTED_DATA,
                v: crypto::chacha_seal(
                    &encryption_key,
                    &crypto::nonce_label("PS-Msg05"),
                    &sub,
                    &[],
                ),
            },
        ]);
        let m6 = tlv8::decode(&transport.exchange("/pair-setup", &request)?);
        validate_pair_reply("pair-setup", &m6, 6)?;
        let state = m6.get(&tlv8::TYPE_STATE).and_then(|v| v.first().copied());
        if state != Some(6) {
            let error = m6.get(&tlv8::TYPE_ERROR).and_then(|v| v.first().copied());
            return Err(format!("pair-setup M6 状态非 6：{:?}", error));
        }
        log("pair-setup: ✓ M6 完成，接收端已保存我们的长期公钥");

        // 解析 M6 加密信封里的接收端身份（长期公钥是 pair-verify 的前置输入，缺失即失败）
        let encrypted = m6
            .get(&tlv8::TYPE_ENCRYPTED_DATA)
            .ok_or_else(|| "pair-setup M6 缺少 encryptedData（无法获得接收端长期公钥）".to_string())?;
        let inner_bytes = crypto::chacha_open(
            &encryption_key,
            &crypto::nonce_label("PS-Msg06"),
            encrypted,
            &[],
        )?;
        Self::verify_m6(session_key, &inner_bytes, log)
    }

    fn verify_m6(session_key: &[u8], inner_bytes: &[u8], log: &dyn Fn(&str)) -> Result<SetupReceiver, String> {
        let inner = tlv8::decode(inner_bytes);
        let receiver_id = inner
            .get(&tlv8::TYPE_IDENTIFIER)
            .filter(|id| !id.is_empty() && id.len() <= 256)
            .ok_or_else(|| "pair-setup M6 接收端标识无效".to_string())?;
        let receiver_key = inner
            .get(&tlv8::TYPE_PUBLIC_KEY)
            .ok_or_else(|| "pair-setup M6 信封缺少 publicKey".to_string())?;
        let receiver_signature = inner
            .get(&tlv8::TYPE_SIGNATURE)
            .ok_or_else(|| "pair-setup M6 信封缺少 signature".to_string())?;
        let receiver_public: [u8; 32] = receiver_key.as_slice().try_into().map_err(|_| {
            "pair-setup: 接收端长期公钥长度非 32 字节".to_string()
        })?;
        let signature_array: [u8; 64] =
            receiver_signature.as_slice().try_into().map_err(|_| {
                "pair-setup: 接收端签名长度非 64 字节".to_string()
            })?;
        let accessory_sign_key = crypto::hkdf_sha512(
            session_key,
            b"Pair-Setup-Accessory-Sign-Salt",
            b"Pair-Setup-Accessory-Sign-Info",
            32,
        );
        let mut verified = Vec::with_capacity(
            accessory_sign_key.len() + receiver_id.len() + receiver_key.len(),
        );
        verified.extend_from_slice(&accessory_sign_key);
        verified.extend_from_slice(receiver_id);
        verified.extend_from_slice(receiver_key);
        let valid = crypto::ed25519_verify(&receiver_public, &verified, &signature_array);
        log(&format!(
            "pair-setup: 接收端身份 id={} key_fp={} 签名校验={}",
            String::from_utf8_lossy(receiver_id),
            receiver_key_fingerprint(&receiver_public),
            valid
        ));
        if !valid { return Err(RECEIVER_PROOF_REJECTED.into()); }
        Ok(SetupReceiver { key: receiver_public, identifier: receiver_id.clone() })
    }
}

/// AirPlay `/pair-verify` 客户端（M1/M3）：每次会话的临时 X25519 + 长期 ed25519
/// 签名，完成后得到控制通道的 ChaCha20 密钥（write=我们发出的方向）。
pub struct PairVerifyClient;

pub(crate) const M2_SIGNATURE_MISMATCH: &str = "pair-verify M2 receiver signature mismatch";
pub(crate) const RECEIVER_PROOF_REJECTED: &str = "invalid receiver identity proof";

/// 控制通道密钥：write_key 是我们**发出**方向，read_key 是我们**接收**方向
/// （对照接收端实现：接收端 readKey = "Control-Write-…"，即我们发出的方向）。
#[derive(Debug, Clone)]
pub struct ControlKeys {
    pub write_key: [u8; 32],
    pub read_key: [u8; 32],
    pub shared_secret: [u8; 32],
    pub receiver: ReceiverProof,
}

#[derive(Debug, Clone)]
pub struct ReceiverProof {
    pub identifier: Vec<u8>,
    signed: Vec<u8>,
    signature: Vec<u8>,
}

impl ReceiverProof {
    pub(crate) fn identifier_fingerprint(&self) -> String {
        bytes_to_hex(&crypto::sha512(&[&self.identifier])[..8])
    }

    pub(crate) fn new(identifier: Vec<u8>, signed: Vec<u8>, signature: Vec<u8>) -> Self {
        Self { identifier, signed, signature }
    }

    pub fn verifies(&self, public_key: &[u8; 32]) -> bool {
        <&[u8; 64]>::try_from(self.signature.as_slice())
            .is_ok_and(|signature| crypto::ed25519_verify(public_key, &self.signed, signature))
    }
}

impl PairVerifyClient {
    /// M1..M4；完成后 transport 上层即可切换控制通道加密。
    /// Regular pairing always verifies the receiver before answering M2.
    pub fn run<T: TlvTransport>(
        identity: &ControllerIdentity,
        transport: &mut T,
        receiver_static_public: Option<&[u8; 32]>,
        log: &dyn Fn(&str),
    ) -> Result<ControlKeys, String> {
        let key = receiver_static_public.ok_or("pair-verify: no authenticated receiver key")?;
        Self::verify_pin(identity, transport, key, log, &mut None)
    }

    /// Keep the rejected transcript only in this connection attempt. Never send M3 on mismatch.
    pub(crate) fn verify_pin<T: TlvTransport>(
        identity: &ControllerIdentity, transport: &mut T, key: &[u8; 32], log: &dyn Fn(&str),
        rejected: &mut Option<ReceiverProof>,
    ) -> Result<ControlKeys, String> {
        *rejected = None;
        Self::exchange(identity, transport, Some(key), None, log, |proof| *rejected = Some(proof))
    }

    /// An old pairing record can defer M2 verification until encrypted session /info.
    /// The caller must attribute and verify the receiver key before media or pin persistence.
    pub(crate) fn begin_legacy_migration<T: TlvTransport>(
        identity: &ControllerIdentity, transport: &mut T, log: &dyn Fn(&str),
    ) -> Result<ControlKeys, String> {
        Self::exchange(identity, transport, None, None, log, |_| {})
    }

    fn exchange<T: TlvTransport>(
        identity: &ControllerIdentity, transport: &mut T, receiver_static_public: Option<&[u8; 32]>,
        setup_identifier: Option<&[u8]>, log: &dyn Fn(&str), on_mismatch: impl FnOnce(ReceiverProof),
    ) -> Result<ControlKeys, String> {
        // M1: 临时 X25519 公钥
        let ephemeral = X25519KeyPair::generate();
        let request = tlv8::encode(&[
            Item {
                t: tlv8::TYPE_STATE,
                v: vec![1],
            },
            Item {
                t: tlv8::TYPE_PUBLIC_KEY,
                v: ephemeral.public.to_vec(),
            },
        ]);
        let m2 = tlv8::decode(&transport.exchange("/pair-verify", &request)?);
        validate_pair_reply("pair-verify", &m2, 2)?;
        let receiver_ephemeral_bytes = m2
            .get(&tlv8::TYPE_PUBLIC_KEY)
            .ok_or_else(|| "pair-verify M2 缺少 publicKey".to_string())?;
        let receiver_ephemeral: [u8; 32] =
            receiver_ephemeral_bytes.as_slice().try_into().map_err(|_| {
                "pair-verify M2 临时公钥长度非 32 字节".to_string()
            })?;
        let encrypted = m2
            .get(&tlv8::TYPE_ENCRYPTED_DATA)
            .ok_or_else(|| "pair-verify M2 缺少 encryptedData".to_string())?;

        // Classify only a well-formed, decrypted signature mismatch for the bounded retry.
        let reject_proof = |category, reason| {
            log(&format!("pair-verify M2: receiver proof rejected category={category} reason={reason}"));
            RECEIVER_PROOF_REJECTED.to_owned()
        };
        let shared = ephemeral.shared(&receiver_ephemeral);
        if shared == [0; 32] {
            return Err(reject_proof("decrypt_failed", "x25519_zero_shared_secret"));
        }
        let encryption_key = crypto::hkdf_sha512(
            &shared,
            b"Pair-Verify-Encrypt-Salt",
            b"Pair-Verify-Encrypt-Info",
            32,
        );
        let inner_bytes = crypto::chacha_open(
            &encryption_key,
            &crypto::nonce_label("PV-Msg02"),
            encrypted,
            &[],
        ).map_err(|_| reject_proof("decrypt_failed", "aead_open"))?;
        let inner = tlv8::decode(&inner_bytes);
        let receiver_id = inner
            .get(&tlv8::TYPE_IDENTIFIER)
            .filter(|id| !id.is_empty() && id.len() <= 256)
            .ok_or_else(|| reject_proof("identity_fields_invalid", "receiver_identifier"))?;
        let receiver_signature = inner
            .get(&tlv8::TYPE_SIGNATURE)
            .ok_or_else(|| reject_proof("identity_fields_invalid", "receiver_signature_missing"))?;

        let mut signed = Vec::with_capacity(receiver_ephemeral.len() + receiver_id.len() + ephemeral.public.len());
        signed.extend_from_slice(&receiver_ephemeral);
        signed.extend_from_slice(receiver_id);
        signed.extend_from_slice(&ephemeral.public);
        let receiver = ReceiverProof::new(receiver_id.clone(), signed, receiver_signature.clone());
        if receiver_signature.len() != 64 {
            return Err(reject_proof("identity_fields_invalid", "receiver_signature_length"));
        }
        if let Some(static_public) = receiver_static_public {
            if !receiver.verifies(static_public) {
                log("pair-verify M2: receiver proof rejected category=signature_invalid reason=receiver_signature_mismatch");
                on_mismatch(receiver);
                return Err(M2_SIGNATURE_MISMATCH.into());
            }
            if setup_identifier.is_some_and(|id| id != receiver.identifier.as_slice()) {
                return Err(reject_proof("identity_fields_invalid", "setup_identifier_mismatch"));
            }
            log("pair-verify: receiver signature verified");
        }

        // M3: 我们的长期签名（临时公钥 || 控制器 ID || 接收端临时公钥）
        let identifier_bytes = identity.pairing_id.as_bytes();
        let mut signed = Vec::with_capacity(
            ephemeral.public.len() + identifier_bytes.len() + receiver_ephemeral.len(),
        );
        signed.extend_from_slice(&ephemeral.public);
        signed.extend_from_slice(identifier_bytes);
        signed.extend_from_slice(&receiver_ephemeral);
        let signature = Ed25519KeyPair::from_private_bytes(identity.private_key).sign(&signed);
        let sub = tlv8::encode(&[
            Item {
                t: tlv8::TYPE_IDENTIFIER,
                v: identifier_bytes.to_vec(),
            },
            Item {
                t: tlv8::TYPE_SIGNATURE,
                v: signature.to_vec(),
            },
        ]);
        let request = tlv8::encode(&[
            Item {
                t: tlv8::TYPE_STATE,
                v: vec![3],
            },
            Item {
                t: tlv8::TYPE_ENCRYPTED_DATA,
                v: crypto::chacha_seal(
                    &encryption_key,
                    &crypto::nonce_label("PV-Msg03"),
                    &sub,
                    &[],
                ),
            },
        ]);
        let m4 = tlv8::decode(&transport.exchange("/pair-verify", &request)?);
        validate_pair_reply("pair-verify", &m4, 4)?;
        log("pair-verify: M4 accepted, control keys derived");

        // 方向对照接收端实现：接收端 readKey="Control-Write-…"（即我们发出的方向）
        let write_key: [u8; 32] = crypto::hkdf_sha512(
            &shared,
            b"Control-Salt",
            b"Control-Write-Encryption-Key",
            32,
        )
        .try_into()
        .map_err(|_| "控制通道写密钥派生长度异常".to_string())?;
        let read_key: [u8; 32] = crypto::hkdf_sha512(
            &shared,
            b"Control-Salt",
            b"Control-Read-Encryption-Key",
            32,
        )
        .try_into()
        .map_err(|_| "控制通道读密钥派生长度异常".to_string())?;
        Ok(ControlKeys {
            write_key,
            read_key,
            shared_secret: shared,
            receiver,
        })
    }
}

fn bytes_to_hex(bytes: &[u8]) -> String {
    let mut out = String::with_capacity(bytes.len() * 2);
    for byte in bytes {
        out.push(HEX_CHARS[(byte >> 4) as usize] as char);
        out.push(HEX_CHARS[(byte & 0x0F) as usize] as char);
    }
    out
}

/// Stable diagnostic fingerprint, separate from the credential filename and verification key.
pub(crate) fn receiver_key_fingerprint(key: &[u8; 32]) -> String {
    bytes_to_hex(&crypto::sha512(&[key])[..8])
}

fn hex_to_bytes(hex: &str) -> Option<Vec<u8>> {
    let raw = hex.as_bytes();
    if raw.len() % 2 != 0 {
        return None;
    }
    let mut out = Vec::with_capacity(raw.len() / 2);
    for pair in raw.chunks(2) {
        let high = (pair[0] as char).to_digit(16)?;
        let low = (pair[1] as char).to_digit(16)?;
        out.push(((high << 4) | low) as u8);
    }
    Some(out)
}


// A state number identifies the reply step, including replies that reject that step.
// WinPlay returns State=4, Error=2 when the controller is unknown or its signature fails.
fn validate_pair_reply(operation: &str, reply: &std::collections::HashMap<u8, Vec<u8>>, expected: u8) -> Result<(), String> {
    if let Some(error) = reply.get(&tlv8::TYPE_ERROR) {
        return Err(format!("{operation} M{expected} 接收端拒绝：error={:?}", error));
    }
    if reply.get(&tlv8::TYPE_STATE).map(Vec::as_slice) != Some(&[expected][..]) {
        return Err(format!("{operation} M{expected} 状态无效"));
    }
    Ok(())
}

#[cfg(test)]
mod setup_retry_tests {
    use super::*;

    #[test]
    fn only_complete_unambiguous_temporary_m2_can_request_backoff() {
        for code in 0..=255 {
            let delay = setup_retry_delay(&[6, 1, 2, 7, 1, code]);
            assert_eq!(delay, matches!(code, 3 | 6 | 7).then_some((code, std::time::Duration::from_secs(5))));
        }
        for malformed in [
            &[7, 1, 7][..], &[6, 1, 4, 7, 1, 3], &[6, 2, 2, 0, 7, 1, 7], &[6, 1, 2, 7, 2, 3, 0],
            &[6, 1, 2, 7, 1, 2, 7, 1, 3], &[6, 1, 2, 7, 1, 3, 6, 1, 2],
            &[6, 1, 2, 7, 1, 3, 2, 1, 1], &[6, 1, 2, 7, 1, 3, 8], &[6, 1, 2, 7, 1, 3, 8, 2, 1],
            &[6, 1, 2, 7, 1, 3, 8, 1, 3, 8, 1, 7],
        ] {
            assert_eq!(setup_retry_delay(malformed), None, "{malformed:?}");
        }
    }

    #[test]
    fn retry_delay_is_little_endian_seconds_and_never_shortened() {
        for size in [1, 2, 4, 8] {
            let mut reply = vec![7, 1, 3, 8, size, 7];
            reply.resize(5 + size as usize, 0);
            reply.extend([6, 1, 2]);
            assert_eq!(setup_retry_delay(&reply), Some((3, std::time::Duration::from_secs(7))));
        }
        for delay in [&[0][..], &[1, 0], &[1, 11], &[2, 0, 1], &[3, 1, 0, 0], &[8, 1, 0, 0, 0, 0, 0, 0, 1]] {
            assert_eq!(setup_retry_delay(&[&[6, 1, 2, 7, 1, 3, 8], delay].concat()), None);
        }
    }
}

#[cfg(test)]
mod verify_tests {
    use super::*;
    use std::cell::RefCell;

    #[derive(Clone, Copy)]
    enum M2Fault {
        ZeroSharedSecret,
        InvalidCiphertext,
        MissingIdentifier,
        MissingSignature,
        ShortSignature,
    }

    struct Receiver {
        signing: Ed25519KeyPair,
        reject: bool,
        ephemeral: X25519KeyPair,
        shared: Option<[u8; 32]>,
        m2_fault: Option<M2Fault>,
        saw_m3: bool,
    }

    impl Receiver {
        fn new() -> Self {
            Self { signing: Ed25519KeyPair::generate(), reject: false, ephemeral: X25519KeyPair::generate(),
                shared: None, m2_fault: None, saw_m3: false }
        }
    }

    impl TlvTransport for Receiver {
        fn exchange(&mut self, path: &str, body: &[u8]) -> Result<Vec<u8>, String> {
            assert_eq!(path, "/pair-verify");
            let request = tlv8::decode(body);
            if request[&tlv8::TYPE_STATE] == [1] {
                let peer: [u8; 32] = request[&tlv8::TYPE_PUBLIC_KEY].as_slice().try_into().unwrap();
                let shared = self.ephemeral.shared(&peer);
                self.shared = Some(shared);
                let key = crypto::hkdf_sha512(&shared, b"Pair-Verify-Encrypt-Salt", b"Pair-Verify-Encrypt-Info", 32);
                let mut fields = vec![
                    Item { t: tlv8::TYPE_IDENTIFIER, v: b"test-receiver".to_vec() },
                    Item { t: tlv8::TYPE_SIGNATURE, v: self.signing.sign(&[
                        self.ephemeral.public.as_slice(), b"test-receiver", &peer,
                    ].concat()).to_vec() },
                ];
                match self.m2_fault {
                    Some(M2Fault::MissingIdentifier) => { fields.remove(0); }
                    Some(M2Fault::MissingSignature) => { fields.pop(); }
                    Some(M2Fault::ShortSignature) => fields[1].v.truncate(63),
                    _ => {}
                }
                let mut encrypted = crypto::chacha_seal(&key, &crypto::nonce_label("PV-Msg02"), &tlv8::encode(&fields), &[]);
                if matches!(self.m2_fault, Some(M2Fault::InvalidCiphertext)) { encrypted[0] ^= 1; }
                let public = if matches!(self.m2_fault, Some(M2Fault::ZeroSharedSecret)) { [0; 32] } else { self.ephemeral.public };
                Ok(tlv8::encode(&[
                    Item { t: tlv8::TYPE_STATE, v: vec![2] },
                    Item { t: tlv8::TYPE_PUBLIC_KEY, v: public.to_vec() },
                    Item { t: tlv8::TYPE_ENCRYPTED_DATA, v: encrypted },
                ]))
            } else {
                assert_eq!(request[&tlv8::TYPE_STATE], [3]);
                self.saw_m3 = true;
                let mut reply = vec![Item { t: tlv8::TYPE_STATE, v: vec![4] }];
                if self.reject {
                    reply.push(Item { t: tlv8::TYPE_ERROR, v: vec![2] });
                }
                Ok(tlv8::encode(&reply))
            }
        }
    }

    #[test]
    fn normal_pair_verification_requires_a_receiver_key() {
        let pair = Ed25519KeyPair::generate();
        let identity = ControllerIdentity { pairing_id: "controller".into(), private_key: pair.private, public_key: pair.public };
        let mut receiver = Receiver::new();
        assert!(PairVerifyClient::run(&identity, &mut receiver, None, &|_| {}).is_err());
        assert!(receiver.shared.is_none());
    }

    #[test]
    fn rejected_m2_only_binds_the_same_key_and_does_not_send_m3() {
        let pair = Ed25519KeyPair::generate();
        let identity = ControllerIdentity { pairing_id: "controller".into(), private_key: pair.private, public_key: pair.public };
        let mut receiver = Receiver::new();
        let mut rejected = None;
        let result = PairVerifyClient::verify_pin(&identity, &mut receiver, &pair.public, &|_| {}, &mut rejected);
        assert_eq!(result.unwrap_err(), M2_SIGNATURE_MISMATCH);
        assert!(!receiver.saw_m3);
        let proof = rejected.unwrap();
        assert!(proof.verifies(&receiver.signing.public));
        assert!(!proof.verifies(&pair.public));
        assert_eq!(proof.identifier_fingerprint().len(), 16);
    }

    #[test]
    fn a_bad_signature_against_a_known_receiver_key_cannot_reach_m3() {
        let pair = Ed25519KeyPair::generate();
        let identity = ControllerIdentity { pairing_id: "controller".into(), private_key: pair.private, public_key: pair.public };
        let mut receiver = Receiver::new();
        assert_m2_diagnosis(&identity, &mut receiver, pair.public, "signature_invalid", "receiver_signature_mismatch");
    }

    #[test]
    fn pair_verify_m2_diagnoses_ciphertext_and_identity_field_failures() {
        let pair = Ed25519KeyPair::generate();
        let identity = ControllerIdentity { pairing_id: "controller".into(), private_key: pair.private, public_key: pair.public };
        for (fault, category, reason) in [
            (M2Fault::ZeroSharedSecret, "decrypt_failed", "x25519_zero_shared_secret"),
            (M2Fault::InvalidCiphertext, "decrypt_failed", "aead_open"),
            (M2Fault::MissingIdentifier, "identity_fields_invalid", "receiver_identifier"),
            (M2Fault::MissingSignature, "identity_fields_invalid", "receiver_signature_missing"),
            (M2Fault::ShortSignature, "identity_fields_invalid", "receiver_signature_length"),
        ] {
            let mut receiver = Receiver { m2_fault: Some(fault), ..Receiver::new() };
            let receiver_key = receiver.signing.public;
            assert_m2_diagnosis(&identity, &mut receiver, receiver_key, category, reason);
        }
    }

    fn assert_m2_diagnosis(identity: &ControllerIdentity, receiver: &mut Receiver,
                           key: [u8; 32], category: &str, reason: &str) {
        let logs = RefCell::new(Vec::new());
        let error = PairVerifyClient::run(identity, receiver, Some(&key),
            &|line| logs.borrow_mut().push(line.to_owned())).unwrap_err();
        assert_eq!(error, if reason == "receiver_signature_mismatch" { M2_SIGNATURE_MISMATCH } else { RECEIVER_PROOF_REJECTED });
        assert!(!receiver.saw_m3);
        assert_eq!(logs.into_inner(), [format!("pair-verify M2: receiver proof rejected category={category} reason={reason}")]);
    }

    fn signed_setup_peer(key: &Ed25519KeyPair, id: &[u8], corrupt: bool) -> Result<SetupReceiver, String> {
        let session = [0x23; 64];
        let prefix = crypto::hkdf_sha512(&session, b"Pair-Setup-Accessory-Sign-Salt",
            b"Pair-Setup-Accessory-Sign-Info", 32);
        let mut signature = key.sign(&[prefix.as_slice(), id, &key.public].concat());
        if corrupt { signature[0] ^= 1; }
        let fields = tlv8::encode(&[
            Item { t: tlv8::TYPE_IDENTIFIER, v: id.to_vec() },
            Item { t: tlv8::TYPE_PUBLIC_KEY, v: key.public.to_vec() },
            Item { t: tlv8::TYPE_SIGNATURE, v: signature.to_vec() },
        ]);
        PairSetupClient::verify_m6(&session, &fields, &|_| {})
    }

    #[test]
    fn recovery_accepts_a_key_rotated_again_at_setup_only_after_fresh_verify() {
        let pair = Ed25519KeyPair::generate();
        let identity = ControllerIdentity { pairing_id: "controller".into(), private_key: pair.private, public_key: pair.public };
        let saved = Ed25519KeyPair::generate().public;
        let mut stale = Receiver::new();
        assert_m2_diagnosis(&identity, &mut stale, saved, "signature_invalid", "receiver_signature_mismatch");
        let mut fresh = Receiver::new();
        let peer = signed_setup_peer(&fresh.signing, b"test-receiver", false).unwrap();
        assert_ne!(peer.key, stale.signing.public);
        assert_ne!(peer.key, saved);
        let verified = peer.verify(&identity, &mut fresh, &|_| {}).unwrap();
        assert!(fresh.saw_m3 && verified.receiver.verifies(&peer.key));
        assert!(!verified.receiver.verifies(&stale.signing.public));
    }

    #[test]
    fn recovery_rejects_invalid_m6_or_a_different_identity_before_m3() {
        let pair = Ed25519KeyPair::generate();
        let identity = ControllerIdentity { pairing_id: "controller".into(), private_key: pair.private, public_key: pair.public };
        let mut fresh = Receiver::new();
        assert!(signed_setup_peer(&fresh.signing, b"test-receiver", true).is_err());
        assert!(signed_setup_peer(&fresh.signing, b"", false).is_err());
        for peer in [
            signed_setup_peer(&fresh.signing, b"other", false).unwrap(),
            signed_setup_peer(&Ed25519KeyPair::generate(), b"test-receiver", false).unwrap(),
        ] {
            assert!(peer.verify(&identity, &mut fresh, &|_| {}).is_err());
            assert!(!fresh.saw_m3);
        }
        fresh.reject = true;
        let peer = signed_setup_peer(&fresh.signing, b"test-receiver", false).unwrap();
        assert!(peer.verify(&identity, &mut fresh, &|_| {}).is_err());
        assert!(fresh.saw_m3);
    }

    #[test]
    fn rejected_m4_never_produces_control_keys() {
        let pair = Ed25519KeyPair::generate();
        let identity = ControllerIdentity { pairing_id: "test-controller".into(), private_key: pair.private, public_key: pair.public };
        for reject in [true, false] {
            let mut receiver = Receiver { reject, ..Receiver::new() };
            let receiver_key = receiver.signing.public;
            let result = PairVerifyClient::run(&identity, &mut receiver, Some(&receiver_key), &|_| {});
            if reject {
                let error = result.err().expect("State=4 plus Error=2 is a refusal");
                assert!(error.contains("M4") && error.contains("[2]"));
            } else {
                let keys = result.ok().expect("successful M4 still derives keys");
                assert_eq!(keys.shared_secret, receiver.shared.unwrap());
                assert_eq!(keys.write_key.to_vec(), crypto::hkdf_sha512(&keys.shared_secret, b"Control-Salt", b"Control-Write-Encryption-Key", 32));
            }
        }
    }

    #[test]
    fn verify_requires_exact_state_and_no_error_tlv() {
        for step in [2, 4] {
            let good = tlv8::decode(&[6, 1, step]);
            assert!(validate_pair_reply("pair-verify", &good, step).is_ok());
            for wire in [vec![6, 1, step, 7, 1, 2], vec![6, 1, step, 7, 0], vec![6, 1, step + 1], vec![6, 2, step, 0], vec![]] {
                assert!(validate_pair_reply("pair-verify", &tlv8::decode(&wire), step).is_err());
            }
        }
    }
}

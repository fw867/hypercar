//! Bounded, diagnostic-only inspection of a few AAC access units on a worker.
//! Reports prove decoder observations only, never speaker output or transport validity.

const MAX_AUS: usize = 8;
const MAX_AU_BYTES: usize = 4096;
const MAX_PCM_BYTES: usize = 256 * 1024;

use std::sync::{Arc, Mutex, OnceLock, atomic::{AtomicU64, Ordering}, mpsc::{self, SyncSender, Receiver}};
use tokio::sync::watch;
use crate::buffered_ownership::Ownership;

static SERVICE: OnceLock<Option<SyncSender<Job>>>=OnceLock::new();
static NEXT_PROBE: AtomicU64=AtomicU64::new(1);

// Initialization happens only in new(), on the RTSP setup worker. The process owns
// one worker and one queued job; idle/overlapping stream instances hold no quota.
fn service()->Option<SyncSender<Job>> {
    SERVICE.get_or_init(|| {
        let (tx,rx)=mpsc::sync_channel::<Job>(1);
        std::thread::Builder::new().name("aac-selfcheck".into()).spawn(move|| worker_loop(rx)).ok()?;
        Some(tx)
    }).clone()
}

#[derive(Clone,Copy)]
struct Stamp { rtsp:u64,stream:i64,rate:u32,generation:u64,epoch:u64,probe:u64, navigation:Option<u64> }
struct Job {
    stamp:Stamp,aus:Vec<Vec<u8>>,
    ownership:watch::Receiver<Ownership>,epoch:Arc<AtomicU64>,mailbox:ReportMailbox,
}
struct Report { stamp:Stamp,text:String, status:&'static str }
type ReportMailbox=Arc<Mutex<Option<Report>>>;

struct NavigationSampler {
    window: std::ops::Range<u64>,
    epoch: Arc<AtomicU64>,
    mailbox: ReportMailbox,
    samples: Sampler,
}

impl Drop for NavigationSampler {
    fn drop(&mut self) { self.epoch.fetch_add(1, Ordering::AcqRel); }
}

/// Construct only when debug logging is enabled, on the RTSP setup worker.
/// One process-wide worker slot bounds stalled vendor codecs across reconnects.
pub(crate) struct AacSelfCheck {
    rtsp:u64,stream:i64,rate:u32,
    ownership:watch::Receiver<Ownership>,
    epoch:Arc<AtomicU64>,
    tx:SyncSender<Job>,
    mailbox:ReportMailbox,
    sampler:Sampler,
    navigation: Option<NavigationSampler>,
}
impl AacSelfCheck {
    pub(crate) fn new(rtsp:u64,stream:i64,rate:u32,ownership:watch::Receiver<Ownership>)->Option<Self> {
        if !matches!(rate,44_100|48_000) { return None; }
        let tx=service()?;
        let mailbox=Arc::new(Mutex::new(None));
        let epoch=Arc::new(AtomicU64::new(0));
        Some(Self { rtsp,stream,rate,ownership,epoch,tx,mailbox,sampler:Sampler::default(),navigation:None })
    }

    /// Bounded copies and try_send only; never operates a codec, logs or joins.
    pub(crate) fn offer_scheduled(&mut self, generation:u64, payload:&[u8], scheduled_ns:Option<u64>, provenance:Option<u64>) {
        let (sampler, epoch, mailbox, navigation) = if let Some(nav) = &mut self.navigation {
            let window = &nav.window;
            let written_ns = crate::timing::monotonic_nanos();
            if provenance != Some(window.start) || !window.contains(&written_ns)
                || !scheduled_ns.is_some_and(|scheduled| window.contains(&scheduled)) {
                return;
            }
            (&mut nav.samples, &nav.epoch, &nav.mailbox, Some(window.start))
        } else {
            (&mut self.sampler, &self.epoch, &self.mailbox, None)
        };
        let stamp=Stamp { rtsp:self.rtsp,stream:self.stream,rate:self.rate,generation,
            epoch:epoch.load(Ordering::Acquire),probe:0,navigation };
        // The supplied generation tags the copy without taking a watch lock here.
        // Ownership is checked by the worker before/after decode and at consumption.
        let Some(aus)=sampler.offer(generation,payload) else { return; };
        let stamp=Stamp { probe:NEXT_PROBE.fetch_add(1,Ordering::Relaxed),..stamp };
        // A full/disconnected queue skips this diagnostic, leaving normal media untouched.
        let _=self.tx.try_send(Job { stamp,aus,ownership:self.ownership.clone(),epoch:epoch.clone(),mailbox:mailbox.clone() });
    }

    #[cfg(all(test, not(target_os="android")))]
    fn offer(&mut self, generation:u64, payload:&[u8]) {
        self.offer_scheduled(generation, payload, None, None);
    }

    pub(crate) fn arm_navigation(&mut self, ack_ns: u64, deadline_ns: u64) {
        // Pause regular sampling and retain its partial batch or in-flight result.
        self.navigation = Some(NavigationSampler { window: ack_ns..deadline_ns,
            epoch: Arc::new(AtomicU64::new(0)), mailbox: Arc::new(Mutex::new(None)), samples: Sampler::default() });
    }

    pub(crate) fn finish_navigation(&mut self, ack_ns: u64) -> Option<&'static str> {
        if self.navigation.as_ref()?.window.start != ack_ns { return None; }
        let nav = self.navigation.take()?;
        take_report(&self.ownership, &nav.epoch, &nav.mailbox)
            .filter(|report| report.stamp.navigation == Some(ack_ns)).map(|report| report.status)
    }

    /// Pause/ownership loss revokes old work and permits a fresh batch after resume.
    pub(crate) fn invalidate(&mut self) {
        self.epoch.fetch_add(1,Ordering::AcqRel);
        self.sampler.invalidate();
        self.navigation = None;
    }

    pub(crate) fn take_report(&mut self)->Option<String> {
        take_report(&self.ownership, &self.epoch, &self.mailbox).map(|report| report.text)
    }
}

fn take_report(ownership: &watch::Receiver<Ownership>, epoch: &AtomicU64, mailbox: &ReportMailbox) -> Option<Report> {
    // The audio side never waits for the worker's latest-result mailbox.
    let report = mailbox.try_lock().ok()?.take()?;
    current(ownership, epoch, report.stamp).then_some(report)
}
impl Drop for AacSelfCheck {
    fn drop(&mut self) { self.epoch.fetch_add(1,Ordering::AcqRel); }
}
fn worker_loop(rx:Receiver<Job>) {
    while let Ok(job)=rx.recv() {
        if let Some(report)=report_for_job(&job,|aus,rate,valid| decode_batch(aus,rate,valid)) {
            publish_report(&job,report);
        }
    }
}
fn publish_report(job:&Job,report:Report) {
    // Blocking is allowed only on this background worker. One global worker
    // completes jobs in order, so the newest result replaces an older unconsumed
    // report instead of being lost behind it. Recheck after taking the lock.
    if let Ok(mut mailbox)=job.mailbox.lock() {
        if current(&job.ownership,&job.epoch,report.stamp) { *mailbox=Some(report); }
    }
}
fn report_for_job(job:&Job,
    decode:impl FnOnce(&[Vec<u8>],u32,&dyn Fn()->bool)->Observation)->Option<Report> {
    let valid=|| current(&job.ownership,&job.epoch,job.stamp);
    if !valid() { return None; }
    let observation=decode(&job.aus,job.stamp.rate,&valid);
    // No logging from this worker. Keep stale ownership/lifecycle out of the outlet.
    if !valid() { return None; }
    let status=classification(&observation.stats,observation.eos,observation.problem);
    let reason=observation.problem.unwrap_or(if status=="inconclusive" {
        "priming_or_insufficient_output"
    } else { "bounded_decode_observed" });
    let text=format!("AAC-SELFCHECK: RTSP#{} stream={} generation={} rate={} probe={} result={} reason={} aus_in={} pcm_frames={} pcm_nonzero={} eos={} scope=local_decoder_only",
        job.stamp.rtsp,job.stamp.stream,job.stamp.generation,job.stamp.rate,job.stamp.probe,
        status,reason,observation.aus_in,observation.stats.frames,observation.stats.nonzero,observation.eos);
    Some(Report { stamp:job.stamp,text,status })
}
fn current(ownership:&watch::Receiver<Ownership>,epoch:&AtomicU64,stamp:Stamp)->bool {
    if ownership.has_changed().is_err() { return false; }
    let owner=*ownership.borrow();
    is_current(epoch,stamp.epoch,owner.owned,owner.losses,stamp.generation)
}

#[cfg(not(target_os="android"))]
fn decode_batch(_aus:&[Vec<u8>],_rate:u32,_valid:impl Fn()->bool)->Observation {
    Observation { problem:Some("android_decoder_unavailable"),..Observation::default() }
}
#[cfg(target_os="android")]
fn decode_batch(aus:&[Vec<u8>],rate:u32,valid:impl Fn()->bool)->Observation {
    let deadline=std::time::Instant::now()+std::time::Duration::from_secs(1);
    if !valid() { return Observation { problem:Some("cancelled"),..Observation::default() }; }
    match platform::Decoder::new(rate) {
        Ok(mut decoder)=>run_probe_until(&mut decoder,aus,rate,valid,deadline),
        Err(reason)=>Observation { problem:Some(reason),..Observation::default() }
    }
}

enum Decoded { Wait, Pcm(PcmStats,usize,bool) }
trait ProbeDecoder {
    /// None submits EOS. False means a bounded input dequeue had no buffer.
    fn queue(&mut self, payload: Option<&[u8]>, pts: u64) -> Result<bool, &'static str>;
    fn poll(&mut self) -> Result<Decoded, &'static str>;
}
#[derive(Default)]
struct Observation { stats: PcmStats, bytes:usize, eos:bool, problem:Option<&'static str>, aus_in:usize }
#[cfg(test)]
fn run_probe(decoder: &mut impl ProbeDecoder, aus: &[Vec<u8>], rate:u32, valid:impl Fn()->bool) -> Observation {
    run_probe_until(decoder,aus,rate,valid,std::time::Instant::now()+std::time::Duration::from_secs(1))
}
fn run_probe_until(decoder: &mut impl ProbeDecoder, aus: &[Vec<u8>], rate:u32, valid:impl Fn()->bool,deadline:std::time::Instant) -> Observation {
    let mut result=Observation::default();
    let mut eos_queued=false;
    // Also bound zero-time format-change/broken-codec floods independently of time.
    for _ in 0..512 {
        if !valid() { result.problem=Some("cancelled"); return result; }
        if std::time::Instant::now()>=deadline { break; }
        if !eos_queued {
            let payload=aus.get(result.aus_in).map(Vec::as_slice);
            match decoder.queue(payload,result.aus_in as u64*1024*1_000_000/rate as u64) {
                Ok(true)=>if payload.is_some() { result.aus_in+=1; } else { eos_queued=true; },
                Ok(false)=>{},
                Err(reason)=>{ result.problem=Some(reason); return result; }
            }
        }
        match decoder.poll() {
            Ok(Decoded::Wait)=>{},
            Ok(Decoded::Pcm(stats,bytes,eos))=>{
                if bytes>MAX_PCM_BYTES.saturating_sub(result.bytes) {
                    result.problem=Some("total_output_limit"); return result;
                }
                result.bytes+=bytes;
                result.stats.frames+=stats.frames;
                result.stats.nonzero |= stats.nonzero;
                if eos {
                    result.eos=true;
                    if !eos_queued { result.problem=Some("premature_eos"); }
                    return result;
                }
            }
            Err(reason)=>{ result.problem=Some(reason); return result; }
        }
    }
    result.problem=Some("decode_budget_or_iteration_limit");
    result
}
fn is_current(epoch:&std::sync::atomic::AtomicU64,expected:u64,owned:bool,losses:u64,generation:u64)->bool {
    owned && losses==generation && epoch.load(std::sync::atomic::Ordering::Acquire)==expected
}

#[derive(Default, Debug)]
struct PcmStats { frames: usize, nonzero: bool }

fn inspect_pcm(data: &[u8], offset: i32, size: i32, encoding: i32) -> Result<PcmStats, &'static str> {
    let offset=usize::try_from(offset).map_err(|_| "negative_output_offset")?;
    let size=usize::try_from(size).map_err(|_| "negative_output_size")?;
    let end=offset.checked_add(size).ok_or("output_overflow")?;
    let pcm=data.get(offset..end).ok_or("output_bounds")?;
    if size>MAX_PCM_BYTES { return Err("output_limit"); }
    let sample_bytes=match encoding { 2=>2,4=>4,_=>return Err("unsupported_pcm_encoding") };
    if size % (sample_bytes*2)!=0 { return Err("incomplete_stereo_pcm"); }
    let mut stats=PcmStats { frames:size/(sample_bytes*2),nonzero:false };
    for sample in pcm.chunks_exact(sample_bytes) {
        if encoding==2 {
            stats.nonzero |= i16::from_le_bytes([sample[0],sample[1]])!=0;
        } else {
            let value=f32::from_le_bytes([sample[0],sample[1],sample[2],sample[3]]);
            if !value.is_finite() { return Err("nonfinite_float_pcm"); }
            stats.nonzero |= value!=0.0;
        }
    }
    Ok(stats)
}

fn classification(stats: &PcmStats, eos: bool, problem: Option<&str>) -> &'static str {
    if problem.is_some() { "inconclusive" }
    else if stats.frames>0 && stats.nonzero { "decoded_nonzero" }
    else if eos && stats.frames>=2048 { "decoded_silent" }
    else { "inconclusive" }
}

#[derive(Default)]
struct Sampler { generation: Option<u64>, aus: Vec<Vec<u8>>, submitted: bool }
impl Sampler {
    fn offer(&mut self, generation: u64, payload: &[u8]) -> Option<Vec<Vec<u8>>> {
        if self.generation!=Some(generation) { self.invalidate(); self.generation=Some(generation); }
        if self.submitted || payload.is_empty() || payload.len()>MAX_AU_BYTES { return None; }
        self.aus.push(payload.to_vec());
        if self.aus.len()!=MAX_AUS { return None; }
        self.submitted=true;
        Some(std::mem::take(&mut self.aus))
    }
    fn invalidate(&mut self) { self.aus.clear(); self.submitted=false; self.generation=None; }
}

#[cfg(target_os="android")]
mod platform {
    use super::*;
    use std::ffi::{c_char,c_void};
    #[repr(C)]
    #[derive(Default)]
    struct BufferInfo { offset:i32,size:i32,pts:i64,flags:u32 }
    #[link(name="mediandk")]
    extern "C" {
        fn AMediaCodec_createDecoderByType(mime:*const c_char)->*mut c_void;
        fn AMediaCodec_configure(codec:*mut c_void,format:*const c_void,window:*mut c_void,crypto:*mut c_void,flags:u32)->i32;
        fn AMediaCodec_start(codec:*mut c_void)->i32;
        fn AMediaCodec_stop(codec:*mut c_void)->i32;
        fn AMediaCodec_delete(codec:*mut c_void)->i32;
        fn AMediaCodec_dequeueInputBuffer(codec:*mut c_void,timeout_us:i64)->isize;
        fn AMediaCodec_getInputBuffer(codec:*mut c_void,index:usize,size:*mut usize)->*mut u8;
        fn AMediaCodec_queueInputBuffer(codec:*mut c_void,index:usize,offset:libc::off_t,size:usize,pts:u64,flags:u32)->i32;
        fn AMediaCodec_dequeueOutputBuffer(codec:*mut c_void,info:*mut BufferInfo,timeout_us:i64)->isize;
        fn AMediaCodec_getOutputBuffer(codec:*mut c_void,index:usize,size:*mut usize)->*mut u8;
        fn AMediaCodec_releaseOutputBuffer(codec:*mut c_void,index:usize,render:bool)->i32;
        fn AMediaCodec_getOutputFormat(codec:*mut c_void)->*mut c_void;
        fn AMediaFormat_new()->*mut c_void;
        fn AMediaFormat_delete(format:*mut c_void)->i32;
        fn AMediaFormat_setString(format:*mut c_void,key:*const c_char,value:*const c_char);
        fn AMediaFormat_setInt32(format:*mut c_void,key:*const c_char,value:i32);
        fn AMediaFormat_getInt32(format:*mut c_void,key:*const c_char,value:*mut i32)->bool;
        fn AMediaFormat_setBuffer(format:*mut c_void,key:*const c_char,data:*const c_void,size:usize);
    }
    pub(super) struct Decoder { codec:*mut c_void,started:bool,rate:u32,encoding:Option<i32> }
    impl Decoder {
        pub(super) fn new(rate:u32)->Result<Self,&'static str> {
            if !matches!(rate,44_100|48_000) { return Err("unsupported_rate"); }
            unsafe {
                let codec=AMediaCodec_createDecoderByType(b"audio/mp4a-latm\0".as_ptr().cast());
                if codec.is_null() { return Err("decoder_unavailable"); }
                let mut decoder=Self { codec,started:false,rate,encoding:None };
                let format=AMediaFormat_new();
                if format.is_null() { return Err("decoder_format_allocation"); }
                AMediaFormat_setString(format,b"mime\0".as_ptr().cast(),b"audio/mp4a-latm\0".as_ptr().cast());
                AMediaFormat_setInt32(format,b"sample-rate\0".as_ptr().cast(),rate as i32);
                AMediaFormat_setInt32(format,b"channel-count\0".as_ptr().cast(),2);
                AMediaFormat_setInt32(format,b"aac-profile\0".as_ptr().cast(),2);
                AMediaFormat_setInt32(format,b"pcm-encoding\0".as_ptr().cast(),2);
                AMediaFormat_setInt32(format,b"max-input-size\0".as_ptr().cast(),MAX_AU_BYTES as i32);
                // AAC-LC AudioSpecificConfig: indexed 44.1/48 kHz, stereo, no ADTS.
                let asc=if rate==44_100 { [0x12u8,0x10] } else { [0x11u8,0x90] };
                AMediaFormat_setBuffer(format,b"csd-0\0".as_ptr().cast(),asc.as_ptr().cast(),asc.len());
                let configured=AMediaCodec_configure(codec,format,std::ptr::null_mut(),std::ptr::null_mut(),0);
                AMediaFormat_delete(format);
                if configured!=0 { return Err("decoder_configure"); }
                if AMediaCodec_start(codec)!=0 { return Err("decoder_start"); }
                decoder.started=true;
                Ok(decoder)
            }
        }
        fn read_format(&mut self)->Result<(),&'static str> {
            unsafe {
                let format=AMediaCodec_getOutputFormat(self.codec);
                if format.is_null() { return Err("decoder_missing_output_format"); }
                let mut rate=0; let mut channels=0; let mut encoding=2;
                let has_rate=AMediaFormat_getInt32(format,b"sample-rate\0".as_ptr().cast(),&mut rate);
                let has_channels=AMediaFormat_getInt32(format,b"channel-count\0".as_ptr().cast(),&mut channels);
                // Android defaults to signed 16-bit PCM if this optional key is absent.
                AMediaFormat_getInt32(format,b"pcm-encoding\0".as_ptr().cast(),&mut encoding);
                AMediaFormat_delete(format);
                if !has_rate || !has_channels || rate!=self.rate as i32 || channels!=2 {
                    return Err("decoder_output_rate_or_channels");
                }
                if !matches!(encoding,2|4) { return Err("unsupported_pcm_encoding"); }
                self.encoding=Some(encoding);
                Ok(())
            }
        }
    }
    impl ProbeDecoder for Decoder {
        fn queue(&mut self,payload:Option<&[u8]>,pts:u64)->Result<bool,&'static str> {
            unsafe {
                let index=AMediaCodec_dequeueInputBuffer(self.codec,1000);
                if index== -1 { return Ok(false); }
                if index<0 { return Err("decoder_input_dequeue"); }
                let payload=payload.unwrap_or(&[]);
                if !payload.is_empty() {
                    let mut capacity=0;
                    let buffer=AMediaCodec_getInputBuffer(self.codec,index as usize,&mut capacity);
                    if buffer.is_null() || capacity<payload.len() { return Err("decoder_input_bounds"); }
                    std::ptr::copy_nonoverlapping(payload.as_ptr(),buffer,payload.len());
                }
                let flags=if payload.is_empty() {4} else {0};
                if AMediaCodec_queueInputBuffer(self.codec,index as usize,0,payload.len(),pts,flags)!=0 {
                    return Err("decoder_input_queue");
                }
                Ok(true)
            }
        }
        fn poll(&mut self)->Result<Decoded,&'static str> {
            unsafe {
                let mut info=BufferInfo::default();
                let index=AMediaCodec_dequeueOutputBuffer(self.codec,&mut info,1000);
                if index== -1 || index== -3 { return Ok(Decoded::Wait); }
                if index== -2 { self.read_format()?; return Ok(Decoded::Wait); }
                if index<0 { return Err("decoder_output_dequeue"); }
                let result=(|| {
                    if self.encoding.is_none() { self.read_format()?; }
                    let mut capacity=0;
                    let buffer=AMediaCodec_getOutputBuffer(self.codec,index as usize,&mut capacity);
                    let offset=usize::try_from(info.offset).map_err(|_| "negative_output_offset")?;
                    let size=usize::try_from(info.size).map_err(|_| "negative_output_size")?;
                    if size>MAX_PCM_BYTES || offset.checked_add(size).is_none_or(|end| end>capacity) || (size>0 && buffer.is_null()) {
                        return Err("decoder_output_bounds");
                    }
                    // Ignore codec config; never read a null buffer for empty EOS output.
                    let pcm=if size==0 || info.flags&2!=0 { PcmStats::default() } else {
                        let bytes=std::slice::from_raw_parts(buffer.add(offset),size);
                        inspect_pcm(bytes,0,info.size,self.encoding.ok_or("decoder_unknown_format")?)?
                    };
                    Ok(Decoded::Pcm(pcm,size,info.flags&4!=0))
                })();
                let released=AMediaCodec_releaseOutputBuffer(self.codec,index as usize,false);
                if released!=0 { return Err("decoder_output_release"); }
                result
            }
        }
    }
    impl Drop for Decoder {
        fn drop(&mut self) { unsafe {
            if self.started { AMediaCodec_stop(self.codec); }
            AMediaCodec_delete(self.codec);
        } }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    struct FakeDecoder { output:std::collections::VecDeque<Result<Decoded,&'static str>>, queued:usize }
    impl ProbeDecoder for FakeDecoder {
        fn queue(&mut self,_payload:Option<&[u8]>,_pts:u64)->Result<bool,&'static str> { self.queued+=1; Ok(true) }
        fn poll(&mut self)->Result<Decoded,&'static str> { self.output.pop_front().unwrap_or(Ok(Decoded::Wait)) }
    }

    #[cfg(not(target_os="android"))]
    struct BarrierDecoder<'a> { entered:&'a SyncSender<()>,release:&'a Receiver<()>,started:bool,polls:usize }
    #[cfg(not(target_os="android"))]
    impl ProbeDecoder for BarrierDecoder<'_> {
        fn queue(&mut self,_payload:Option<&[u8]>,_pts:u64)->Result<bool,&'static str> {
            if !self.started {
                self.started=true;
                self.entered.send(()).map_err(|_| "test_barrier_closed")?;
                self.release.recv_timeout(std::time::Duration::from_secs(2)).map_err(|_| "test_barrier_timeout")?;
            }
            Ok(true)
        }
        fn poll(&mut self)->Result<Decoded,&'static str> {
            self.polls+=1;
            if self.polls==9 { Ok(Decoded::Pcm(PcmStats {frames:4096,nonzero:true},16384,true)) }
            else { Ok(Decoded::Wait) }
        }
    }

    // Test-owned worker scheduling adds an acknowledgement after the real report
    // decision and send, making stale-result assertions independent of scheduling.
    #[cfg(not(target_os="android"))]
    fn barrier_probe()->(watch::Sender<Ownership>,AacSelfCheck,Receiver<()>,SyncSender<()>,Receiver<()>) {
        let (owner,ownership)=watch::channel(Ownership {owned:true,losses:3,..Ownership::default()});
        let (tx,jobs)=mpsc::sync_channel::<Job>(1);
        let mailbox=Arc::new(Mutex::new(None));
        let (entered_tx,entered)=mpsc::sync_channel(1);
        let (release,release_rx)=mpsc::sync_channel(1);
        let (done_tx,done)=mpsc::sync_channel(4);
        let epoch=Arc::new(AtomicU64::new(0));
        std::thread::spawn(move|| {
            while let Ok(job)=jobs.recv() {
                let report=report_for_job(&job,|aus,rate,valid| {
                    let mut decoder=BarrierDecoder {entered:&entered_tx,release:&release_rx,started:false,polls:0};
                    run_probe(&mut decoder,aus,rate,valid)
                });
                if let Some(report)=report { publish_report(&job,report); }
                if done_tx.send(()).is_err() { break; }
            }
        });
        (owner,AacSelfCheck {rtsp:123,stream:456,rate:48000,ownership,epoch,tx,mailbox,sampler:Sampler::default(),navigation:None},entered,release,done)
    }

    #[cfg(not(target_os="android"))]
    #[test]
    fn stalled_decoder_full_queue_never_blocks_offer_and_pause_revokes_old_result() {
        let (_owner,mut probe,entered,release,done)=barrier_probe();
        for _ in 0..8 { probe.offer(3,&[1,2,3]); }
        entered.recv_timeout(std::time::Duration::from_secs(1)).unwrap();
        let (returned_tx,returned)=mpsc::sync_channel(1);
        std::thread::spawn(move|| {
            probe.invalidate();
            for _ in 0..8 { probe.offer(3,&[4,5,6]); }
            // The pending slot is full while the first decode is held at its barrier.
            probe.invalidate();
            for _ in 0..8 { probe.offer(3,&[7,8,9]); }
            let _=returned_tx.send(probe);
        });
        let result=returned.recv_timeout(std::time::Duration::from_millis(500));
        // Release even on a failure so a regression cannot leave a blocked test worker.
        release.send(()).unwrap();
        let mut probe=match result { Ok(probe)=>probe,Err(error)=>panic!("offer blocked on a full diagnostic queue: {error}") };
        done.recv_timeout(std::time::Duration::from_secs(1)).unwrap();
        done.recv_timeout(std::time::Duration::from_secs(1)).unwrap();
        assert!(probe.mailbox.lock().unwrap().is_none(),"paused worker published an old result");
        assert!(probe.take_report().is_none());
        assert!(entered.try_recv().is_err(),"a full queue accepted the third diagnostic batch");
    }

    #[cfg(not(target_os="android"))]
    #[test]
    fn ownership_loss_and_regain_during_decode_suppress_old_generation() {
        let (owner,mut probe,entered,release,done)=barrier_probe();
        for _ in 0..8 { probe.offer(3,&[1,2,3]); }
        entered.recv_timeout(std::time::Duration::from_secs(1)).unwrap();
        owner.send_replace(Ownership {owned:false,losses:4,..Ownership::default()});
        owner.send_replace(Ownership {owned:true,losses:4,..Ownership::default()});
        release.send(()).unwrap();
        done.recv_timeout(std::time::Duration::from_secs(1)).unwrap();
        assert!(probe.mailbox.lock().unwrap().is_none(),"worker published a stale ownership generation");
        assert!(probe.take_report().is_none());
        for _ in 0..8 { probe.offer(4,&[4,5,6]); }
        entered.recv_timeout(std::time::Duration::from_secs(1)).unwrap();
        release.send(()).unwrap();
        done.recv_timeout(std::time::Duration::from_secs(1)).unwrap();
        let report=probe.take_report().expect("fresh ownership should still be diagnosable");
        assert!(report.contains("generation=4 rate=48000"));
        assert!(report.contains("result=decoded_nonzero"));
    }

    #[cfg(not(target_os="android"))]
    #[test]
    fn latest_completed_probe_replaces_unconsumed_stale_report() {
        for change_generation in [false,true] {
            let (owner,mut probe,entered,release,done)=barrier_probe();
            for _ in 0..8 { probe.offer(3,&[1,2,3]); }
            entered.recv_timeout(std::time::Duration::from_secs(1)).unwrap();
            release.send(()).unwrap();
            done.recv_timeout(std::time::Duration::from_secs(1)).unwrap();
            // Leave the old report unconsumed throughout the next entire decode.
            let generation=if change_generation {
                owner.send_replace(Ownership {owned:true,losses:4,..Ownership::default()});
                4
            } else { probe.invalidate(); 3 };
            for _ in 0..8 { probe.offer(generation,&[4,5,6]); }
            entered.recv_timeout(std::time::Duration::from_secs(1)).unwrap();
            release.send(()).unwrap();
            done.recv_timeout(std::time::Duration::from_secs(1)).unwrap();
            let report=probe.take_report().expect("latest result was lost behind an unconsumed stale report");
            assert!(report.contains(&format!("generation={generation} rate=48000")));
            assert!(report.contains("result=decoded_nonzero"));
        }
    }

    #[test]
    fn nav_media_aac_probe_keeps_regular_job_and_resumes_a_partial_regular_batch() {
        let (_owner, ownership) = watch::channel(Ownership { owned: true, losses: 3, ..Ownership::default() });
        let (tx, rx) = mpsc::sync_channel(1);
        let mut probe = AacSelfCheck { rtsp: 123, stream: 456, rate: 48_000, ownership,
            epoch: Arc::new(AtomicU64::new(0)), tx, mailbox: Arc::new(Mutex::new(None)), sampler: Sampler::default(), navigation: None };
        for _ in 0..8 { probe.offer_scheduled(3, &[1], None, None); }
        let regular = rx.try_recv().unwrap();
        let ack = crate::timing::monotonic_nanos();
        probe.arm_navigation(ack, ack + 5_000_000_000);
        for _ in 0..8 { probe.offer_scheduled(3, &[2], Some(ack), Some(ack)); }
        let navigation = rx.try_recv().unwrap();
        publish_report(&regular, Report { stamp: regular.stamp, text: "regular".into(), status: "decoded_nonzero" });
        publish_report(&navigation, Report { stamp: navigation.stamp, text: "navigation".into(), status: "decoded_silent" });
        assert_eq!(probe.take_report().as_deref(), Some("regular"));
        assert_eq!(probe.finish_navigation(ack), Some("decoded_silent"));

        probe.invalidate();
        for _ in 0..4 { probe.offer_scheduled(3, &[3], None, None); }
        let ack = crate::timing::monotonic_nanos();
        probe.arm_navigation(ack, ack + 5_000_000_000);
        probe.offer_scheduled(3, &[4], Some(ack), Some(ack));
        assert!(probe.finish_navigation(ack).is_none());
        for _ in 0..4 { probe.offer_scheduled(3, &[5], None, None); }
        let next = rx.try_recv().unwrap();
        assert!(next.stamp.navigation.is_none());
        assert_eq!(next.aus, [vec![vec![3]; 4], vec![vec![5]; 4]].concat());
    }

    #[test]
    fn nav_media_aac_probe_excludes_old_scheduled_aus_and_reports_only_its_teardown() {
        let (owner, ownership) = watch::channel(Ownership { owned: true, losses: 3, lost_at: None, regained_at: None });
        let (tx, rx) = mpsc::sync_channel(1);
        let mut probe = AacSelfCheck { rtsp: 123, stream: 456, rate: 48_000, ownership,
            epoch: Arc::new(AtomicU64::new(0)), tx, mailbox: Arc::new(Mutex::new(None)), sampler: Sampler::default(), navigation: None };
        let now = crate::timing::monotonic_nanos();
        let ack = now.saturating_sub(10);
        probe.arm_navigation(ack, now + 5_000_000_000);
        for _ in 0..8 {
            probe.offer_scheduled(3, &[1], Some(ack.saturating_sub(1)), Some(ack));
            probe.offer_scheduled(3, &[1], Some(ack), None);
            probe.offer_scheduled(3, &[1], Some(ack), Some(ack.saturating_sub(1)));
        }
        assert!(rx.try_recv().is_err());
        for _ in 0..8 { probe.offer_scheduled(3, &[2], Some(ack), Some(ack)); }
        let job = rx.try_recv().unwrap();
        assert_eq!(job.stamp.navigation, Some(ack));
        assert_eq!(job.aus, vec![vec![2]; 8]);
        publish_report(&job, Report { stamp: job.stamp, text: "nav probe".into(), status: "decoded_nonzero" });
        assert!(probe.take_report().is_none());
        assert!(probe.finish_navigation(ack.wrapping_add(1)).is_none());
        assert_eq!(probe.finish_navigation(ack), Some("decoded_nonzero"));
        assert!(!current(&probe.ownership, &job.epoch, job.stamp));
        drop(owner);
    }

    #[cfg(not(target_os="android"))]
    #[test]
    fn busy_mailbox_never_blocks_audio_report_consumer() {
        let (_owner,mut probe,entered,release,done)=barrier_probe();
        for _ in 0..8 { probe.offer(3,&[1,2,3]); }
        entered.recv_timeout(std::time::Duration::from_secs(1)).unwrap();
        release.send(()).unwrap();
        done.recv_timeout(std::time::Duration::from_secs(1)).unwrap();
        let mailbox=probe.mailbox.clone();
        let held=mailbox.lock().unwrap();
        assert!(held.is_some());
        let (returned_tx,returned)=mpsc::sync_channel(1);
        std::thread::spawn(move|| {
            let report=probe.take_report();
            let _=returned_tx.send((probe,report));
        });
        // The held mutex is the barrier: consume must finish before it is released.
        let result=returned.recv_timeout(std::time::Duration::from_millis(500));
        drop(held);
        let (mut probe,report)=result.expect("take_report blocked on the worker mailbox");
        assert!(report.is_none(),"busy mailbox must be retried later");
        assert!(probe.take_report().is_some(),"busy consume must preserve the latest report");
    }

    #[cfg(not(target_os="android"))]
    #[test]
    fn replacing_stream_can_create_probe_while_previous_instance_is_alive() {
        let (_owner,ownership)=watch::channel(Ownership {owned:true,losses:3,..Ownership::default()});
        let old=AacSelfCheck::new(123,456,48000,ownership.clone()).unwrap();
        let mut new=AacSelfCheck::new(124,457,48000,ownership)
            .expect("a live previous instance must not permanently disable the replacement probe");
        for _ in 0..8 { new.offer(3,&[1,2,3]); }
        let deadline=std::time::Instant::now()+std::time::Duration::from_secs(1);
        let report=loop {
            if let Some(report)=new.take_report() { break report; }
            assert!(std::time::Instant::now()<deadline,"replacement result unavailable");
            std::thread::yield_now();
        };
        assert!(report.starts_with("AAC-SELFCHECK: RTSP#124 stream=457"));
        drop(old);
    }
    #[test]
    fn decoder_driver_retains_priming_output_and_drains_eos() {
        let mut output=std::collections::VecDeque::new();
        for i in 0..9 { output.push_back(Ok(Decoded::Pcm(PcmStats { frames:1024,nonzero:i==8 },4096,i==8))); }
        let mut decoder=FakeDecoder { output,queued:0 };
        let result=run_probe(&mut decoder,&vec![vec![1];8],48000,|| true);
        assert_eq!(result.aus_in,8);
        assert!(result.eos);
        assert_eq!(result.stats.frames,9216);
        assert_eq!(classification(&result.stats,result.eos,result.problem),"decoded_nonzero");
        assert_eq!(decoder.queued,9);
    }
    #[test]
    fn decoder_cancellation_error_and_output_flood_are_inconclusive() {
        let mut decoder=FakeDecoder { output:std::collections::VecDeque::new(),queued:0 };
        let cancelled=run_probe(&mut decoder,&vec![vec![1];8],48000,|| false);
        assert_eq!(cancelled.problem,Some("cancelled"));
        assert_eq!(decoder.queued,0);
        decoder.output.push_back(Err("decoder_failed"));
        assert_eq!(run_probe(&mut decoder,&vec![vec![1];8],48000,|| true).problem,Some("decoder_failed"));
        decoder.output.push_back(Ok(Decoded::Pcm(PcmStats { frames:1,nonzero:true },MAX_PCM_BYTES+1,false)));
        let flood=run_probe(&mut decoder,&vec![vec![1];8],48000,|| true);
        assert_eq!(flood.problem,Some("total_output_limit"));
        assert_eq!(classification(&flood.stats,flood.eos,flood.problem),"inconclusive");
    }
    #[test]
    fn lost_and_regained_or_invalidated_probe_is_rejected() {
        use std::sync::atomic::{AtomicU64,Ordering};
        let epoch=AtomicU64::new(4);
        assert!(is_current(&epoch,4,true,3,3));
        assert!(!is_current(&epoch,4,false,3,3));
        assert!(!is_current(&epoch,4,true,4,3));
        epoch.store(5,Ordering::Release);
        assert!(!is_current(&epoch,4,true,3,3));
    }

    #[cfg(not(target_os="android"))]
    #[test]
    fn worker_report_is_scoped_and_stale_reports_are_suppressed() {
        let (owner,ownership)=watch::channel(Ownership { owned:true,losses:3,..Ownership::default() });
        // Exercise the real worker loop through private test-owned queues, without
        // reserving the process-wide production quota used by concurrent RTSP tests.
        let (tx,jobs)=mpsc::sync_channel(1);
        let mailbox=Arc::new(Mutex::new(None));
        let epoch=Arc::new(AtomicU64::new(0));
        std::thread::spawn(move|| worker_loop(jobs));
        let mut probe=AacSelfCheck {rtsp:123,stream:456,rate:48000,ownership,epoch,tx,mailbox,sampler:Sampler::default(),navigation:None};
        for _ in 0..8 { probe.offer(3,&[1,2,3]); }
        let deadline=std::time::Instant::now()+std::time::Duration::from_secs(1);
        let report=loop {
            if let Some(report)=probe.take_report() { break report; }
            assert!(std::time::Instant::now()<deadline,"worker failed to return bounded diagnostic");
            std::thread::yield_now();
        };
        assert!(report.starts_with("AAC-SELFCHECK: RTSP#123 stream=456 generation=3 rate=48000 probe="));
        assert!(report.contains("result=inconclusive reason=android_decoder_unavailable"));
        let stamp=Stamp {rtsp:123,stream:456,rate:48000,generation:3,epoch:0,probe:99,navigation:None};
        probe.invalidate();
        *probe.mailbox.lock().unwrap()=Some(Report { stamp,text:"stale_pause".into(),status:"inconclusive" });
        assert!(probe.take_report().is_none());
        let stamp=Stamp {epoch:1,..stamp};
        owner.send_replace(Ownership {owned:true,losses:4,..Ownership::default()});
        *probe.mailbox.lock().unwrap()=Some(Report {stamp,text:"stale_ownership".into(),status:"inconclusive"});
        assert!(probe.take_report().is_none());
        let epoch=probe.epoch.clone();
        drop(probe);
        assert_eq!(epoch.load(Ordering::Acquire),2);
    }

    #[cfg(target_os="android")]
    #[test]
    fn device_diagnostic_decodes_sine_and_silence_at_both_rates() {
        for rate in [44_100,48_000] {
            for silent in [true,false] {
                let mut encoder=crate::aac::AacEncoder::at_rate(rate).unwrap();
                let mut aus=Vec::new();
                for tick in 0..40 {
                    let pcm:Vec<i16>=(0..1024).flat_map(|i| {
                        let sample=if silent {0} else {
                            (((tick*1024+i) as f64*440.0*std::f64::consts::TAU/rate as f64).sin()*6000.0) as i16
                        };
                        [sample,sample]
                    }).collect();
                    aus.extend(encoder.encode(&pcm).unwrap());
                    if aus.len()>=8 { break; }
                    std::thread::sleep(std::time::Duration::from_millis(22));
                }
                assert!(aus.len()>=8,"rate={rate} silent={silent}: insufficient encoded input");
                aus.truncate(8);
                let result=decode_batch(&aus,rate,|| true);
                assert_eq!(classification(&result.stats,result.eos,result.problem),
                    if silent {"decoded_silent"} else {"decoded_nonzero"},
                    "rate={rate} silent={silent} frames={} eos={} reason={:?}",result.stats.frames,result.eos,result.problem);
            }
        }
    }

    #[test]
    fn pcm_offset_and_float_encoding_are_respected() {
        let pcm = [99,99, 0,0, 1,0, 88,88];
        let stats=inspect_pcm(&pcm,2,4,2).unwrap();
        assert_eq!(stats.frames,1);
        assert!(stats.nonzero);
        let float=[0.0f32.to_le_bytes(),(-0.0f32).to_le_bytes()].concat();
        assert!(!inspect_pcm(&float,0,8,4).unwrap().nonzero);
        let float=[0.25f32.to_le_bytes(),0.0f32.to_le_bytes()].concat();
        assert!(inspect_pcm(&float,0,8,4).unwrap().nonzero);
    }

    #[test]
    fn malformed_pcm_never_becomes_a_decoded_result() {
        for (offset,size,encoding) in [(-1,4,2),(0,-1,2),(2,4,2),(0,3,2),(0,4,3)] {
            assert!(inspect_pcm(&[0;4],offset,size,encoding).is_err());
        }
        let nan=[f32::NAN.to_le_bytes(),0.0f32.to_le_bytes()].concat();
        assert!(inspect_pcm(&nan,0,8,4).is_err());
    }

    #[test]
    fn priming_and_partial_output_are_inconclusive() {
        assert_eq!(classification(&PcmStats { frames:1024,nonzero:false },true,None),"inconclusive");
        assert_eq!(classification(&PcmStats { frames:4096,nonzero:false },false,None),"inconclusive");
        assert_eq!(classification(&PcmStats { frames:4096,nonzero:true },true,Some("codec_error")),"inconclusive");
        assert_eq!(classification(&PcmStats { frames:4096,nonzero:false },true,None),"decoded_silent");
        assert_eq!(classification(&PcmStats { frames:1024,nonzero:true },true,None),"decoded_nonzero");
    }

    #[test]
    fn sampler_cannot_mix_ownership_generations() {
        let mut sampler=Sampler::default();
        for _ in 0..7 { assert!(sampler.offer(1,&[1,2]).is_none()); }
        assert!(sampler.offer(2,&[3,4]).is_none());
        for _ in 0..6 { assert!(sampler.offer(2,&[3,4]).is_none()); }
        let batch=sampler.offer(2,&[3,4]).unwrap();
        assert_eq!(batch.len(),8);
        assert!(batch.iter().all(|au| au == &[3,4]));
        assert!(sampler.offer(2,&[3,4]).is_none());
    }

    #[test]
    fn sampler_invalidate_restarts_same_generation_with_bounded_new_samples() {
        let mut sampler=Sampler::default();
        for _ in 0..7 { assert!(sampler.offer(2,&[1,2]).is_none()); }
        assert!(sampler.offer(2,&[1,2]).is_some());
        sampler.invalidate();
        assert!(sampler.offer(2,&[0;4097]).is_none());
        assert!(sampler.offer(2,&[]).is_none());
        for _ in 0..7 { assert!(sampler.offer(2,&[0;4096]).is_none()); }
        let batch=sampler.offer(2,&[0;4096]).unwrap();
        assert_eq!(batch.len(),8);
        assert!(batch.iter().all(|au| au.as_slice()==[0;4096]));
    }
}

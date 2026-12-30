//! Zero-copy in-process FLAC frame decoder exposed to Media3's `RustFlacAudioRenderer`.
//!
//! Eliminates Android's out-of-process `c2.android.flac.decoder` (`media.swcodec`) Binder IPC
//! and `MediaCodec_looper` thread overhead during lossless / Hi-Res FLAC playback on both
//! NetEase Cloud Music and QQ Music.

use std::{
    collections::HashMap,
    sync::{
        atomic::{AtomicI64, Ordering},
        Arc, Mutex, OnceLock,
    },
};

use jni::{
    objects::{JByteArray, JByteBuffer, JClass, JIntArray},
    sys::{jboolean, jint, jlong},
    EnvUnowned,
};
use symphonia_bundle_flac::FlacDecoder;
use symphonia_core::{
    audio::{AudioBufferRef, Signal},
    codecs::{CodecParameters, Decoder, DecoderOptions, CODEC_TYPE_FLAC},
    formats::Packet,
};

struct FlacSession {
    decoder: FlacDecoder,
    channels: usize,
    output_bytes_per_sample: usize,
}

static FLAC_SESSIONS: OnceLock<Mutex<HashMap<i64, Arc<Mutex<FlacSession>>>>> = OnceLock::new();
static NEXT_FLAC_HANDLE: AtomicI64 = AtomicI64::new(1);

fn sessions() -> &'static Mutex<HashMap<i64, Arc<Mutex<FlacSession>>>> {
    FLAC_SESSIONS.get_or_init(|| Mutex::new(HashMap::new()))
}

/// Extracts the raw 34-byte FLAC `STREAMINFO` payload from either:
/// - a bare 34-byte STREAMINFO block,
/// - Media3 `FlacExtractor`'s 42-byte `"fLaC" + 4-byte metadata header + 34-byte STREAMINFO`,
/// - or an MP4 `dfLa` 38-byte metadata block (`4-byte header + 34-byte STREAMINFO`).
fn extract_stream_info(raw: &[u8]) -> Option<&[u8]> {
    if raw.len() == 34 {
        return Some(raw);
    }
    if raw.len() >= 42 && &raw[..4] == b"fLaC" {
        return Some(&raw[8..42]);
    }
    if raw.len() >= 38 && (raw[0] & 0x7F) == 0 {
        let block_len = ((raw[1] as usize) << 16) | ((raw[2] as usize) << 8) | (raw[3] as usize);
        if block_len == 34 {
            return Some(&raw[4..38]);
        }
    }
    None
}

/// Parses key fields from a raw 34-byte FLAC `STREAMINFO` block:
/// `(max_block_samples, sample_rate, channels, bits_per_sample)`.
fn parse_stream_info_fields(si: &[u8]) -> Option<(u32, u32, u32, u32)> {
    if si.len() < 34 {
        return None;
    }
    let max_block_samples = u32::from(u16::from_be_bytes([si[2], si[3]]));
    let sample_rate = (u32::from(si[10]) << 12)
        | (u32::from(si[11]) << 4)
        | (u32::from(si[12]) >> 4);
    let channels = u32::from((si[12] >> 1) & 0x07) + 1;
    let bits_per_sample = ((u32::from(si[12] & 0x01) << 4) | u32::from(si[13] >> 4)) + 1;
    if sample_rate == 0 || channels == 0 || channels > 2 || bits_per_sample == 0 {
        return None;
    }
    let max_block = if max_block_samples == 0 {
        65_535
    } else {
        max_block_samples
    };
    Some((max_block, sample_rate, channels, bits_per_sample))
}

#[no_mangle]
pub extern "system" fn Java_org_yaqmc_android_core_CoreManager_nativeFlacCreate(
    mut env: EnvUnowned<'_>,
    _class: JClass<'_>,
    stream_info: JByteArray<'_>,
    allow_float_output: jboolean,
    out_meta: JIntArray<'_>,
) -> jlong {
    let outcome = env.with_env(|env| -> Result<jlong, jni::errors::Error> {
        let raw = env.convert_byte_array(&stream_info)?;
        let Some(si) = extract_stream_info(&raw) else {
            return Ok(0);
        };
        let Some((max_block, sample_rate, channels, bits_per_sample)) = parse_stream_info_fields(si)
        else {
            return Ok(0);
        };
        let mut params = CodecParameters::new();
        params
            .for_codec(CODEC_TYPE_FLAC)
            .with_extra_data(si.to_vec().into_boxed_slice());
        let Ok(decoder) = FlacDecoder::try_new(&params, &DecoderOptions { verify: false }) else {
            return Ok(0);
        };
        // 16-bit -> PCM_16BIT (2 bytes); >16-bit -> PCM_FLOAT (4 bytes) when sink supports float
        // so Media3 DefaultAudioSink bypasses Java ToInt16/ToFloat AudioProcessors completely
        // while preserving full 24-bit Hi-Res precision straight into AudioFlinger's float mixer.
        let output_bytes_per_sample: u32 = if bits_per_sample > 16 && allow_float_output {
            4
        } else {
            2
        };
        let meta: [jint; 5] = [
            sample_rate as jint,
            channels as jint,
            bits_per_sample as jint,
            max_block as jint,
            output_bytes_per_sample as jint,
        ];
        out_meta.set_region(env, 0, &meta)?;
        let handle = NEXT_FLAC_HANDLE.fetch_add(1, Ordering::Relaxed);
        let session = Arc::new(Mutex::new(FlacSession {
            decoder,
            channels: channels as usize,
            output_bytes_per_sample: output_bytes_per_sample as usize,
        }));
        match sessions().lock() {
            Ok(mut map) => {
                map.insert(handle, session);
            }
            Err(poisoned) => {
                poisoned.into_inner().insert(handle, session);
            }
        }
        Ok(handle)
    });
    match outcome.into_outcome() {
        jni::Outcome::Ok(h) => h,
        _ => 0,
    }
}

#[no_mangle]
pub extern "system" fn Java_org_yaqmc_android_core_CoreManager_nativeFlacDecode(
    mut env: EnvUnowned<'_>,
    _class: JClass<'_>,
    handle: jlong,
    input_buf: JByteBuffer<'_>,
    input_offset: jint,
    input_size: jint,
    output_buf: JByteBuffer<'_>,
) -> jint {
    if handle <= 0 || input_offset < 0 || input_size <= 0 {
        return -1;
    }
    let session = match sessions().lock() {
        Ok(map) => map.get(&handle).map(Arc::clone),
        Err(poisoned) => poisoned.into_inner().get(&handle).map(Arc::clone),
    };
    let Some(session) = session else {
        return -1;
    };

    let outcome = env.with_env(|env| -> Result<jint, jni::errors::Error> {
        let in_ptr = env.get_direct_buffer_address(&input_buf)?;
        let in_cap = env.get_direct_buffer_capacity(&input_buf)?;
        let out_ptr = env.get_direct_buffer_address(&output_buf)?;
        let out_cap = env.get_direct_buffer_capacity(&output_buf)?;
        let offset = input_offset as usize;
        let len = input_size as usize;
        if in_ptr.is_null() || out_ptr.is_null() || offset.saturating_add(len) > in_cap {
            return Ok(-1);
        }
        let in_slice = unsafe { std::slice::from_raw_parts(in_ptr.add(offset), len) };
        let out_slice = unsafe { std::slice::from_raw_parts_mut(out_ptr, out_cap) };

        let mut guard = session
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        let channels = guard.channels;
        let bps_out = guard.output_bytes_per_sample;
        let packet = Packet::new_from_slice(0, 0, 0, in_slice);
        let decoded = match guard.decoder.decode(&packet) {
            Ok(audio) => audio,
            Err(_) => return Ok(-2),
        };
        let AudioBufferRef::S32(buf) = decoded else {
            return Ok(-2);
        };
        if buf.spec().channels.count() < channels {
            return Ok(-2);
        }
        let frames = buf.frames();
        let needed = frames * channels * bps_out;
        if needed > out_slice.len() {
            return Ok(-3);
        }

        // Fast interleaved PCM packing directly into Media3's direct ByteBuffer using
        // bounds-check-free zipped slice iterators so LLVM auto-vectorizes to ARM64 NEON.
        // bps_out == 2 -> signed 16-bit LE PCM; bps_out == 4 -> 32-bit IEEE float LE in [-1, 1].
        const I32_TO_F32_SCALE: f32 = 1.0 / 2_147_483_648.0;
        if channels == 2 {
            let left = &buf.chan(0)[..frames];
            let right = &buf.chan(1)[..frames];
            match bps_out {
                2 => {
                    for ((&l, &r), dst) in left
                        .iter()
                        .zip(right.iter())
                        .zip(out_slice[..needed].chunks_exact_mut(4))
                    {
                        let lb = ((l >> 16) as i16).to_le_bytes();
                        let rb = ((r >> 16) as i16).to_le_bytes();
                        dst[0] = lb[0];
                        dst[1] = lb[1];
                        dst[2] = rb[0];
                        dst[3] = rb[1];
                    }
                }
                4 => {
                    for ((&l, &r), dst) in left
                        .iter()
                        .zip(right.iter())
                        .zip(out_slice[..needed].chunks_exact_mut(8))
                    {
                        let lb = ((l as f32) * I32_TO_F32_SCALE).to_le_bytes();
                        let rb = ((r as f32) * I32_TO_F32_SCALE).to_le_bytes();
                        dst[0..4].copy_from_slice(&lb);
                        dst[4..8].copy_from_slice(&rb);
                    }
                }
                _ => return Ok(-2),
            }
        } else {
            let mut dst = 0usize;
            for i in 0..frames {
                for ch in 0..channels {
                    let sample = buf.chan(ch)[i];
                    match bps_out {
                        2 => {
                            let b = ((sample >> 16) as i16).to_le_bytes();
                            out_slice[dst] = b[0];
                            out_slice[dst + 1] = b[1];
                            dst += 2;
                        }
                        4 => {
                            let b = ((sample as f32) * I32_TO_F32_SCALE).to_le_bytes();
                            out_slice[dst..dst + 4].copy_from_slice(&b);
                            dst += 4;
                        }
                        _ => return Ok(-2),
                    }
                }
            }
        }
        Ok(needed as jint)
    });
    match outcome.into_outcome() {
        jni::Outcome::Ok(bytes) => bytes,
        _ => -2,
    }
}

#[no_mangle]
pub extern "system" fn Java_org_yaqmc_android_core_CoreManager_nativeFlacReset(
    _env: EnvUnowned<'_>,
    _class: JClass<'_>,
    handle: jlong,
) {
    let session = match sessions().lock() {
        Ok(map) => map.get(&handle).map(Arc::clone),
        Err(poisoned) => poisoned.into_inner().get(&handle).map(Arc::clone),
    };
    if let Some(session) = session {
        let mut guard = session
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        guard.decoder.reset();
    }
}

#[no_mangle]
pub extern "system" fn Java_org_yaqmc_android_core_CoreManager_nativeFlacDestroy(
    _env: EnvUnowned<'_>,
    _class: JClass<'_>,
    handle: jlong,
) {
    match sessions().lock() {
        Ok(mut map) => {
            map.remove(&handle);
        }
        Err(poisoned) => {
            poisoned.into_inner().remove(&handle);
        }
    }
}

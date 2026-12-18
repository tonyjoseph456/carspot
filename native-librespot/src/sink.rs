use std::sync::Arc;

use jni::objects::{GlobalRef, JValue};
use jni::sys::jint;
use jni::JavaVM;
use librespot_playback::audio_backend::{Sink, SinkError, SinkResult};
use librespot_playback::convert::Converter;
use librespot_playback::decoder::AudioPacket;
use zerocopy::IntoBytes;

pub struct AndroidAudioSink {
    vm: Arc<JavaVM>,
    callback: GlobalRef,
    _pcm_buffer_ref: GlobalRef,
    pcm_ptr: *mut u8,
    pcm_cap: usize,
}

// Safety: `pcm_ptr` points to the pinned DirectByteBuffer held alive by `_pcm_buffer_ref`
// for the entire lifetime of this sink, and is written sequentially on librespot's player thread.
unsafe impl Send for AndroidAudioSink {}

impl AndroidAudioSink {
    pub fn new(
        vm: Arc<JavaVM>,
        callback: GlobalRef,
        pcm_buffer_ref: GlobalRef,
        pcm_ptr: *mut u8,
        pcm_cap: usize,
    ) -> Self {
        Self {
            vm,
            callback,
            _pcm_buffer_ref: pcm_buffer_ref,
            pcm_ptr,
            pcm_cap,
        }
    }

    fn call_void(&self, method: &str) -> SinkResult<()> {
        let mut env = self
            .vm
            .attach_current_thread()
            .map_err(|e| SinkError::StateChange(format!("JNI attach failed: {e}")))?;

        let res = env.call_method(self.callback.as_obj(), method, "()V", &[]);
        if let Err(err) = res {
            let _ = env.exception_clear();
            return Err(SinkError::StateChange(format!(
                "Java {method} threw exception: {err}"
            )));
        }
        if env.exception_check().unwrap_or(false) {
            let _ = env.exception_clear();
            return Err(SinkError::StateChange(format!(
                "Pending Java exception after {method}"
            )));
        }
        Ok(())
    }

    fn write_bytes(&self, data: &[u8]) -> SinkResult<()> {
        if data.is_empty() {
            return Ok(());
        }
        if self.pcm_ptr.is_null() || self.pcm_cap == 0 {
            return Err(SinkError::InvalidParams(
                "Direct PCM buffer is null or zero-capacity".to_string(),
            ));
        }

        let mut env = self
            .vm
            .attach_current_thread()
            .map_err(|e| SinkError::OnWrite(format!("JNI attach failed: {e}")))?;

        for chunk in data.chunks(self.pcm_cap) {
            // Safety: `chunk.len() <= self.pcm_cap` and `pcm_ptr` targets a valid DirectByteBuffer
            // kept alive by `_pcm_buffer_ref`.
            unsafe {
                std::ptr::copy_nonoverlapping(chunk.as_ptr(), self.pcm_ptr, chunk.len());
            }

            let len = chunk.len() as jint;
            let res = env.call_method(
                self.callback.as_obj(),
                "onAudioWrite",
                "(I)V",
                &[JValue::Int(len)],
            );
            if let Err(err) = res {
                let _ = env.exception_clear();
                return Err(SinkError::OnWrite(format!(
                    "Java onAudioWrite failed: {err}"
                )));
            }
            if env.exception_check().unwrap_or(false) {
                let _ = env.exception_clear();
                return Err(SinkError::OnWrite(
                    "Pending Java exception after onAudioWrite".to_string(),
                ));
            }
        }
        Ok(())
    }
}

impl Sink for AndroidAudioSink {
    fn start(&mut self) -> SinkResult<()> {
        self.call_void("onAudioStart")
    }

    fn stop(&mut self) -> SinkResult<()> {
        self.call_void("onAudioStop")
    }

    fn write(&mut self, packet: AudioPacket, converter: &mut Converter) -> SinkResult<()> {
        match packet {
            AudioPacket::Samples(samples) => {
                let samples_s16 = converter.f64_to_s16(&samples);
                let s16_slice: &[i16] = &samples_s16;
                self.write_bytes(s16_slice.as_bytes())
            }
            AudioPacket::Raw(raw) => self.write_bytes(&raw),
        }
    }
}

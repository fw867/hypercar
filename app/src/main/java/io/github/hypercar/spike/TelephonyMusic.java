package io.github.hypercar.spike;

import android.content.Context;
import android.media.*;
import android.os.Build;

/** PKR110: media explicitly directed to TELEPHONY_TX selects the in-call music mix. */
public final class TelephonyMusic {
    public static boolean supported() {
        return Build.VERSION.SDK_INT == 36 && "OnePlus".equalsIgnoreCase(Build.MANUFACTURER)
            && "PKR110".equals(Build.MODEL);
    }
    public static AudioTrack open(Context context) {
        return new AudioTrack.Builder().setContext(context)
            .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            .setAudioFormat(new AudioFormat.Builder().setSampleRate(48000)
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
            .setBufferSizeInBytes(38400).build();
    }
    // PCM16 LE mono to 48 kHz stereo. Keep interpolation phase across socket reads.
    private final int rate;
    private int phase, previous;
    private boolean initialized;
    public TelephonyMusic(int rate) {
        if(rate!=16000 && rate!=24000 && rate!=44100 && rate!=48000)
            throw new IllegalArgumentException("unsupported PCM rate");
        this.rate=rate;
    }
    public int convert(byte[] src,int length,byte[] dst) {
        if(length<0 || length>src.length || (length&1)!=0) throw new IllegalArgumentException();
        int pos=0;
        for(int i=0;i<length;i+=2) {
            int sample=(src[i]&255)|(src[i+1]<<8);
            if(!initialized){previous=sample; initialized=true;}
            while(phase<48000){
                int v=previous+(int)(((long)sample-previous)*phase/48000);
                dst[pos]=dst[pos+2]=(byte)v;
                dst[pos+1]=dst[pos+3]=(byte)(v>>8);
                pos+=4;
                phase+=rate;
            }
            previous=sample;
            phase-=48000;
        }
        return pos;
    }
}

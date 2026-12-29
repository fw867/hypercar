package io.github.hypercar.spike;
import android.os.ParcelFileDescriptor;

interface IWechatAudioOffer {
    long currentToken();
    boolean phoneMic(long token);
    long offer(long token, in ParcelFileDescriptor socket);
    void ended(long token, long attempt);
    byte[] takeMicTest(long token, long attempt);
}

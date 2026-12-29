package io.github.hypercar.spike;
import android.os.ParcelFileDescriptor;

interface IWechatAudioOffer {
    long currentToken();
    long offer(long token, in ParcelFileDescriptor socket);
    void ended(long token, long attempt);
    boolean confirmCarPlus(long token, long attempt);
}

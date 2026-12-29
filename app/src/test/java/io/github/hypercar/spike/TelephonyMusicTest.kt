package io.github.hypercar.spike
import org.junit.Test
import org.junit.Assert.*
class TelephonyMusicTest {
    @Test fun streaming() {
        for(rate in listOf(16000,24000,44100,48000)){
            val input=ByteArray(rate*2){(it*59).toByte()}
            val dst=ByteArray(48000*4)
            assertEquals(dst.size,TelephonyMusic(rate).convert(input,input.size,dst))
            val c=TelephonyMusic(rate)
            val result=java.io.ByteArrayOutputStream()
            for(i in input.indices step 514){
                val part=input.copyOfRange(i,minOf(i+514,input.size))
                val b=ByteArray(part.size*6)
                result.write(b,0,c.convert(part,part.size,b))
            }
            assertArrayEquals(dst,result.toByteArray())
            for(i in dst.indices step 4){
                assertEquals(dst[i],dst[i+2]); assertEquals(dst[i+1],dst[i+3])
            }
        }
    }
}

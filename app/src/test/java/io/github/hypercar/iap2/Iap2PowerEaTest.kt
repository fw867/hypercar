package io.github.hypercar.iap2
import org.junit.Assert.*
import org.junit.Test
class Iap2PowerEaTest {
 @Test fun wifiObservesBatteryOnlyWhileSubscribedAndLateBroadcastsCannotReplaceNewSnapshot() {
  val samples = mutableListOf<Iap2Power>()
  val closed = mutableListOf<Int>()
  val s = Iap2StatusSubscriptions(wifi = true, power = { error("unexpected polling") }, observePower = {
   val index = samples.size
   samples += Iap2Power(level = 30 + index)
   Iap2PowerObservation(read = { samples[index] }, close = { closed += index })
  })
  val request = Iap2Csm.Frame(0xae00, Iap2Csm.param(6, byteArrayOf()))
  s.handle(request)
  assertTrue(s.drain(0).isEmpty())
  assertTrue(samples.isEmpty())
  s.authenticated()
  assertArrayEquals(Iap2Csm.u16(6, 30), s.drain(0).single().body)
  s.handle(request)
  assertTrue(s.drain(5_000).isEmpty())
  assertEquals(1, samples.size)
  s.handle(Iap2Csm.Frame(0xae02, byteArrayOf()))
  assertEquals(listOf(0), closed)
  s.handle(request)
  assertArrayEquals(Iap2Csm.u16(6, 31), s.drain(6_000).single().body)
  samples[0] = Iap2Power(level = 99)
  assertTrue(s.drain(11_000).isEmpty())
  samples[1] = Iap2Power(level = 32)
  assertArrayEquals(Iap2Csm.u16(6, 32), s.drain(16_000).single().body)
  s.handle(Iap2Csm.Frame(0xae00, Iap2Csm.param(0, byteArrayOf())))
  assertTrue(s.drain(17_000).isEmpty())
  assertEquals(listOf(0, 1), closed)
  assertEquals(2, samples.size)
  s.handle(request)
  assertArrayEquals(Iap2Csm.u16(6, 32), s.drain(18_000).single().body)
  s.reset()
  s.reset()
  assertEquals(listOf(0, 1, 2), closed)
 }
 @Test fun ordinaryWifiPowerRefreshesChangedRequestedFieldsWithoutRestartingOnDuplicateStart() {
  var sample = Iap2Power(false, 0, 70)
  var reads = 0
  val s = Iap2StatusSubscriptions(wifi = true, power = { reads++; sample })
  s.identify("Generic receiver", null)
  val request = Iap2Csm.Frame(0xae00, Iap2Csm.param(4, byteArrayOf()) + Iap2Csm.param(6, byteArrayOf()))
  s.handle(request)
  assertTrue(s.drain(0).isEmpty())
  assertEquals(0, reads)
  s.authenticated()
  assertEquals(listOf(4, 6), s.drain(0).flatMap { Iap2Csm.parseParams(it.body) }.map { it.id })
  sample = Iap2Power(false, 1, 71)
  for (now in 1_000L..4_000L step 1_000L) {
   s.handle(request)
   assertTrue(s.drain(now).isEmpty())
  }
  assertEquals(1, reads)
  assertArrayEquals(Iap2Csm.u16(6, 71), s.drain(5_000).single().body)
  sample = Iap2Power()
  assertTrue(s.drain(10_000).isEmpty())
  sample = Iap2Power(false, 2, 71)
  assertTrue(s.drain(15_000).isEmpty())
  sample = sample.copy(externalCharger = true)
  assertArrayEquals(Iap2Csm.u8(4, 1), s.drain(20_000).single().body)
  assertEquals(5, reads)
 }
 @Test fun bluetoothPowerRestartCannotRevalidateOldQueuedReplies() {
  val status = Iap2StatusSubscriptions(power = { Iap2Power(true, 1, 72) })
  val start = Iap2Csm.Frame(0xae00, Iap2Csm.param(6, byteArrayOf()))
  status.authenticated()
  status.handle(start)
  assertArrayEquals(Iap2Csm.u16(6, 72), status.drain(0).single().body)
  val previous = status.powerWriteGuard()
  status.handle(Iap2Csm.Frame(0xae02, byteArrayOf(1)))
  assertTrue(previous())
  status.handle(Iap2Csm.Frame(0xae02, byteArrayOf()))
  status.handle(start)
  assertArrayEquals(Iap2Csm.u16(6, 72), status.drain(1).single().body)
  assertFalse(previous())
  val fresh = status.powerWriteGuard()
  assertTrue(fresh())
  status.restartLink()
  assertFalse(fresh())
 }
 @Test fun wifiPowerRevokesUnwrittenDeltasOnStopResubscribeAndReconnect() {
  var reads = 0
  val s = Iap2StatusSubscriptions(wifi = true, power = { Iap2Power(true, 1, ++reads) })
  val request = Iap2Csm.Frame(0xae00, Iap2Csm.param(6, byteArrayOf()))
  s.authenticated()
  s.handle(request)
  assertArrayEquals(Iap2Csm.u16(6, 1), s.drain(0).single().body)
  val old = checkNotNull(s.guardWifiReply(s.drain(5_000).single()))
  assertTrue(old.canStart())
  s.handle(Iap2Csm.Frame(0xae02, byteArrayOf()))
  assertTrue(s.drain(10_000).isEmpty())
  assertEquals(2, reads)
  s.handle(request)
  assertArrayEquals(Iap2Csm.u16(6, 3), s.drain(10_000).single().body)
  assertFalse(old.canStart())
  assertFalse(checkNotNull(old.liveSourceAllowsFirstWrite).invoke())
  val replaced = checkNotNull(s.guardWifiReply(s.drain(15_000).single()))
  s.handle(Iap2Csm.Frame(0xae00, Iap2Csm.param(5, byteArrayOf())))
  assertFalse(replaced.canStart())
  val current = checkNotNull(s.guardWifiReply(s.drain(15_001).single()))
  assertArrayEquals(Iap2Csm.u8(5, 1), current.frame.body)
  s.restartLink()
  assertFalse(current.canStart())
  assertFalse(checkNotNull(current.liveSourceAllowsFirstWrite).invoke())
  assertTrue(s.drain(25_000).isEmpty())
  assertEquals(5, reads)
 }
 @Test fun mguWifiKeepsTheOneSecondCadenceAndImmediateSnapshotOnResubscribe() {
  var level = 60
  val s = Iap2StatusSubscriptions(wifi = true, power = { Iap2Power(level = level) },
   observePower = { error("MGU must continue to use its existing snapshot") })
  s.identify("MGU-55-BMW", "BMW Group")
  s.authenticated()
  val request = Iap2Csm.Frame(0xae00, Iap2Csm.param(6, byteArrayOf()))
  s.handle(request)
  assertArrayEquals(Iap2Csm.u16(6, 60), s.drain(0).single().body)
  level = 59
  s.handle(request)
  assertTrue(s.drain(999).isEmpty())
  assertArrayEquals(Iap2Csm.u16(6, 59), s.drain(1_000).single().body)
  assertTrue(s.drain(2_000).isEmpty())
  s.handle(Iap2Csm.Frame(0xae02, byteArrayOf()))
  s.handle(request)
  assertArrayEquals(Iap2Csm.u16(6, 59), s.drain(2_001).single().body)
 }
 @Test fun ordinaryBluetoothPowerRemainsOnDemandAndWifiSourceOnlyNeverSamplesBattery() {
  val bt = Iap2StatusSubscriptions(power = { Iap2Power(level = 60) })
  bt.authenticated()
  val request = Iap2Csm.Frame(0xae00, Iap2Csm.param(6, byteArrayOf()))
  bt.handle(request)
  assertArrayEquals(Iap2Csm.u16(6, 60), bt.drain(0).single().body)
  assertTrue(bt.drain(10_000).isEmpty())
  bt.handle(request)
  assertArrayEquals(Iap2Csm.u16(6, 60), bt.drain(10_001).single().body)

  val wifi = Iap2StatusSubscriptions(wifi = true, power = { error("source-only subscription") })
  wifi.authenticated()
  wifi.handle(Iap2Csm.Frame(0xae00, Iap2Csm.param(0, byteArrayOf()) + Iap2Csm.param(1, byteArrayOf())))
  assertTrue(wifi.drain(0).isEmpty())
  assertTrue(wifi.drain(10_000).isEmpty())
 }
 @Test fun subscribedPowerSendsInitialSnapshotAndOnlyChangedRequestedFields() {
  var sample = Iap2Power(false, 0, 70)
  var reads = 0
  val session = Iap2StatusSubscriptions(power = { reads++; sample })
  session.identify("MGU-55-BMW", "BMW Group")
  val request = Iap2Csm.Frame(0xae00, Iap2Csm.param(4, byteArrayOf()) + Iap2Csm.param(6, byteArrayOf()))
  session.handle(request)
  assertTrue(session.drain(0).isEmpty())
  assertEquals(0, reads)
  session.authenticated()
  assertEquals(listOf(4, 6), session.drain(0).flatMap { Iap2Csm.parseParams(it.body) }.map { it.id })
  sample = Iap2Power(false, 1, 71)
  assertTrue(session.drain(999).isEmpty())
  assertEquals(1, reads)
  assertArrayEquals(Iap2Csm.u16(6, 71), session.drain(1000).single().body)
  sample = Iap2Power()
  assertTrue(session.drain(2000).isEmpty())
  sample = Iap2Power(false, 1, 71)
  assertTrue(session.drain(3000).isEmpty())
  session.handle(Iap2Csm.Frame(0xae02, byteArrayOf()))
  sample = sample.copy(level = 72)
  assertTrue(session.drain(4000).isEmpty())
  session.handle(request)
  assertEquals(2, session.drain(4100).size)
  session.restartLink()
  assertTrue(session.drain(5000).isEmpty())
 }
 @Test fun allReceiversReportRequestedPowerFieldsSeparatelyAfterAuthentication() {
  for (wifi in listOf(false, true)) {
   var reads = 0
   val s = Iap2StatusSubscriptions(wifi = wifi, power = { reads++; Iap2Power(true, 2, 73) })
   s.identify("Generic receiver", null)
   val request = Iap2Csm.Frame(0xae00, listOf(0, 1, 4, 5, 6).fold(byteArrayOf()) { body, id ->
    body + Iap2Csm.param(id, byteArrayOf())
   })
   s.handle(request)
   assertTrue(s.drain().isEmpty())
   s.authenticated()
   val replies = s.drain()
   assertEquals(1, reads)
   assertEquals(listOf(0xae01, 0xae01, 0xae01), replies.map { it.messageId })
   assertArrayEquals(Iap2Csm.u8(4, 1), replies[0].body)
   assertArrayEquals(Iap2Csm.u8(5, 2), replies[1].body)
   assertArrayEquals(Iap2Csm.u16(6, 73), replies[2].body)
   s.reset()
   s.authenticated()
   s.handle(request)
   assertEquals(3, s.drain().size)
  }
 }
 @Test fun eaRequestUsesNumericSessionId() {
  val p=Iap2Csm.parseParams(Iap2Messages.eaOpenSession(10,258))
  assertArrayEquals(byteArrayOf(1,2),p[1].value)
 }
 @Test fun missingPowerSnapshotDoesNotInventBatteryOrChargeState() {
  val s=Iap2StatusSubscriptions();s.authenticated()
  s.handle(Iap2Csm.Frame(0xae00,Iap2Csm.param(6,byteArrayOf())+Iap2Csm.param(4,byteArrayOf())))
  val replies=s.drain(); assertEquals(1,replies.size); assertTrue(replies.single().body.isEmpty())
 }
 @Test fun eaStatusMustMatchRequestedSessionAndClosedRevokesConfirmation() {
  val s=Iap2EaSessions()
  val request=Iap2Csm.parseParams(s.open(10,"protocol"))
  val id=request[1].value.let { ((it[0].toInt() and 255) shl 8) or (it[1].toInt() and 255) }
  fun status(session:Int,state:Int)=Iap2Csm.u16(0,session)+Iap2Csm.u8(1,state)
  assertFalse(s.status(status(id+1,0)));assertFalse(s.allConfirmed)
  assertFalse(s.status(Iap2Csm.u8(0,id)+Iap2Csm.u8(1,0)))
  assertFalse(s.status(status(id,0)+byteArrayOf(0)))
  assertFalse(s.status(status(id,2)))
  assertTrue(s.status(status(id,0)));assertTrue(s.allConfirmed)
  assertTrue(s.status(status(id,1)));assertFalse(s.allConfirmed)
 }
 @Test fun powerReturnsRequestedMeasuredFieldsWithU16LevelOnly() {
  val s=Iap2StatusSubscriptions(power={Iap2Power(true,2,73)});s.authenticated()
  s.handle(Iap2Csm.Frame(0xae00,(0..12).fold(byteArrayOf()){b,id->b+Iap2Csm.param(id,byteArrayOf())}))
  val fields = s.drain().map { Iap2Csm.parseParams(it.body).single().id }
  assertEquals(listOf(4, 5, 6), fields)
  s.handle(Iap2Csm.Frame(0xae00,Iap2Csm.param(6,byteArrayOf())))
  assertArrayEquals(Iap2Csm.u16(6,73),s.drain().single().body)
  s.handle(Iap2Csm.Frame(0xae00,byteArrayOf(0)))
  assertTrue(s.drain().isEmpty())
 }
 @Test fun distinctProtocolsNeedTheirOwnConfirmationAndRetriesKeepSessionIdentity() {
  val s=Iap2EaSessions()
  fun id(b:ByteArray)=Iap2Csm.parseParams(b)[1].value.let { ((it[0].toInt() and 255) shl 8) or (it[1].toInt() and 255) }
  val first=s.open(10,"a");val second=s.open(10,"b")
  assertArrayEquals(first,s.open(10,"a"));assertNotEquals(id(first),id(second))
  s.status(Iap2Csm.u16(0,id(first))+Iap2Csm.u8(1,0));assertFalse(s.allConfirmed)
  s.status(Iap2Csm.u16(0,id(second))+Iap2Csm.u8(1,0));assertTrue(s.allConfirmed)
  assertFalse(s.status(Iap2Csm.u16(0,id(first))+Iap2Csm.u8(1,0)+Iap2Csm.u8(1,1)))
 }
}

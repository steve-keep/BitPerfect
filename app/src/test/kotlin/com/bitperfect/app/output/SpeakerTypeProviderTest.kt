package com.bitperfect.app.output

import android.content.Context
import android.content.pm.ProviderInfo
import androidx.car.app.connection.CarConnection
import androidx.lifecycle.MutableLiveData
import androidx.test.core.app.ApplicationProvider
import com.bitperfect.core.output.OutputDevice
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SpeakerTypeProviderTest {

    private lateinit var provider: SpeakerTypeProvider
    private lateinit var mockOutputRepository: OutputRepository
    private lateinit var testScope: TestScope
    private lateinit var activeDeviceFlow: MutableStateFlow<OutputDevice>
    private lateinit var carConnectionTypeLiveData: MutableLiveData<Int>
    private lateinit var context: Context

    @Before
    fun setUp() {
        val testDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(testDispatcher)
        testScope = TestScope(testDispatcher)

        context = ApplicationProvider.getApplicationContext()
        Shadows.shadowOf(context.packageManager).addOrUpdateProvider(
            ProviderInfo().apply {
                authority = "androidx.car.app.connection"
                packageName = "com.google.android.projection.gearhead"
                name = "CarConnectionProvider"
            }
        )

        carConnectionTypeLiveData = MutableLiveData(CarConnection.CONNECTION_TYPE_NOT_CONNECTED)
        mockkConstructor(CarConnection::class)
        every { anyConstructed<CarConnection>().type } returns carConnectionTypeLiveData

        activeDeviceFlow = MutableStateFlow(OutputDevice.ThisPhone)
        mockOutputRepository = mockk {
            every { activeDevice } returns activeDeviceFlow
        }

        provider = SpeakerTypeProvider(context, testScope)
        provider.setOutputRepository(mockOutputRepository)
    }

    @After
    fun tearDown() {
        provider.clear()
        unmockkAll()
        Dispatchers.resetMain()
    }

    @Test
    fun `initial state is OTHER`() = runTest {
        assertEquals(SpeakerType.OTHER, provider.getCurrentType())
        assertEquals(SpeakerType.OTHER, provider.speakerType.value)
    }

    @Test
    fun `when Android Auto is connected, state updates to ANDROID_AUTO`() = runTest {
        carConnectionTypeLiveData.value = CarConnection.CONNECTION_TYPE_PROJECTION
        advanceUntilIdle()

        assertEquals(SpeakerType.ANDROID_AUTO, provider.getCurrentType())
    }

    @Test
    fun `when active device is Bluetooth, state updates to HEADPHONES`() = runTest {
        activeDeviceFlow.value = OutputDevice.Bluetooth("00:11:22:33:44:55", "Test Headphones", null)
        advanceUntilIdle()

        assertEquals(SpeakerType.HEADPHONES, provider.getCurrentType())
    }

    @Test
    fun `when active device is not Bluetooth and Android Auto is disconnected, state is OTHER`() = runTest {
        carConnectionTypeLiveData.value = CarConnection.CONNECTION_TYPE_PROJECTION
        advanceUntilIdle()
        assertEquals(SpeakerType.ANDROID_AUTO, provider.getCurrentType())

        carConnectionTypeLiveData.value = CarConnection.CONNECTION_TYPE_NOT_CONNECTED
        val mockUsbDevice = mockk<android.hardware.usb.UsbDevice>()
        every { mockUsbDevice.deviceId } returns 1
        activeDeviceFlow.value = OutputDevice.UsbDac(mockUsbDevice, mockk(), "Test DAC")
        advanceUntilIdle()

        assertEquals(SpeakerType.OTHER, provider.getCurrentType())
    }

    @Test
    fun `prioritizes Android Auto over Bluetooth when both are connected`() = runTest {
        carConnectionTypeLiveData.value = CarConnection.CONNECTION_TYPE_PROJECTION
        activeDeviceFlow.value = OutputDevice.Bluetooth("00:11:22:33:44:55", "Test Headphones", null)
        advanceUntilIdle()

        assertEquals(SpeakerType.ANDROID_AUTO, provider.getCurrentType())
    }

    @Test
    fun `when car connection provider is missing, skips CarConnection and still tracks Bluetooth`() = runTest {
        val mockPm = mockk<android.content.pm.PackageManager> {
            every { resolveContentProvider("androidx.car.app.connection", 0) } returns null
        }
        val noCarContext = object : android.content.ContextWrapper(context) {
            override fun getPackageManager(): android.content.pm.PackageManager = mockPm
        }
        val isolatedScope = TestScope(StandardTestDispatcher(testScheduler))
        val isolatedProvider = SpeakerTypeProvider(noCarContext, isolatedScope)
        val isolatedDeviceFlow = MutableStateFlow<OutputDevice>(OutputDevice.ThisPhone)
        val isolatedRepo = mockk<OutputRepository> {
            every { activeDevice } returns isolatedDeviceFlow
        }
        isolatedProvider.setOutputRepository(isolatedRepo)

        carConnectionTypeLiveData.value = CarConnection.CONNECTION_TYPE_PROJECTION
        advanceUntilIdle()
        assertEquals(SpeakerType.OTHER, isolatedProvider.getCurrentType())

        isolatedDeviceFlow.value = OutputDevice.Bluetooth("00:11:22:33:44:55", "Test Headphones", null)
        advanceUntilIdle()
        assertEquals(SpeakerType.HEADPHONES, isolatedProvider.getCurrentType())

        isolatedProvider.clear()
    }
}

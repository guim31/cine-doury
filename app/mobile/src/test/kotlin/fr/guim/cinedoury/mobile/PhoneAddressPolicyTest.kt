package fr.guim.cinedoury.mobile

import fr.guim.cinedoury.core.data.di.dataModule
import fr.guim.cinedoury.core.data.server.AddressResolver
import fr.guim.cinedoury.core.source.SourceConnector
import fr.guim.cinedoury.core.source.fake.InMemorySource
import org.junit.After
import org.junit.Test
import org.koin.core.context.GlobalContext
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** S1: the phone chooses its address as a device that joins any network; the TV as one at home. */
class PhoneAddressPolicyTest {
    private val source = module { single<SourceConnector> { InMemorySource() } }

    @After
    fun stop() = stopKoin()

    @Test
    fun `the phone resolves its address as a roaming device`() {
        stopKoin()
        startKoin {
            allowOverride(true)
            modules(dataModule, source, phoneModule)
        }
        assertTrue(GlobalContext.get().get<AddressResolver>().roaming)
    }

    @Test
    fun `the modules shared with the TV do not`() {
        stopKoin()
        startKoin { modules(dataModule, source) }
        assertFalse(GlobalContext.get().get<AddressResolver>().roaming)
    }
}

package cash.z.ecc.android.sdk.internal.model

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotSame

class SharedRootsTest {
    private class Root(
        val id: Int
    )

    private class Handle(
        val root: Root,
        val release: suspend () -> Unit
    )

    private class Fixture {
        var created = 0
        val freed = mutableListOf<Int>()
        val roots = SharedRoots<Root, Handle>(free = { freed += it.id })

        suspend fun acquire(key: String): Handle =
            roots.acquire(
                key = key,
                create = { Root(++created) },
                isolate = { root, release -> Handle(root, release) }
            )
    }

    @Test
    fun one_root_per_key_however_many_users() =
        runTest {
            val f = Fixture()
            val a = f.acquire("tor")
            val b = f.acquire("tor")
            val c = f.acquire("tor")

            assertEquals(1, f.created)
            assertEquals(1, f.roots.size())
            assertEquals(a.root, b.root)
            assertEquals(a.root, c.root)
            // Each user gets a handle of its own (an isolated client in TorClient.shared).
            assertNotSame(a, b)
        }

    @Test
    fun the_root_is_freed_after_the_last_release_only() =
        runTest {
            val f = Fixture()
            val a = f.acquire("tor")
            val b = f.acquire("tor")

            a.release()
            assertEquals(emptyList(), f.freed)
            assertEquals(1, f.roots.size())

            b.release()
            assertEquals(listOf(1), f.freed)
            assertEquals(0, f.roots.size())

            // A later user starts a new root.
            f.acquire("tor")
            assertEquals(2, f.created)
        }

    @Test
    fun different_keys_get_different_roots() =
        runTest {
            val f = Fixture()
            val a = f.acquire("tor")
            val b = f.acquire("engine")

            assertEquals(2, f.created)
            assertEquals(2, f.roots.size())
            assertNotSame(a.root, b.root)
        }

    @Test
    fun a_double_release_fails() =
        runTest {
            val f = Fixture()
            val a = f.acquire("tor")
            a.release()

            assertFailsWith<IllegalStateException> { a.release() }
        }

    @Test
    fun a_failed_isolate_frees_a_root_nobody_uses() =
        runTest {
            val f = Fixture()
            assertFailsWith<IllegalStateException> {
                f.roots.acquire("tor", create = { Root(++f.created) }, isolate = { _, _ -> error("no handle") })
            }

            assertEquals(listOf(1), f.freed)
            assertEquals(0, f.roots.size())
        }

    @Test
    fun a_failed_isolate_keeps_a_root_others_use() =
        runTest {
            val f = Fixture()
            f.acquire("tor")
            assertFailsWith<IllegalStateException> {
                f.roots.acquire("tor", create = { Root(++f.created) }, isolate = { _, _ -> error("no handle") })
            }

            assertEquals(emptyList(), f.freed)
            assertEquals(1, f.roots.size())
        }
}

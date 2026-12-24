package pro.ikili.kibicomputers.core.wasi.p1

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import pro.ikili.kibicomputers.core.testing.KnownDifferences
import java.nio.file.Path

/** wasi-testsuite の p1 のうち Rust（[WasiTestsuite]） */
class WasiTestsuiteRustTest {
    @Test
    fun `Rustのテストは、既知の差のほかは全部通る`(@TempDir temp: Path) = WasiTestsuite.check(
        "rust",
        count = 46,
        temp,
        KnownDifferences {
            // 落ちる場所は、テストのソース（`<名前>.rs`）の行と列から、panic の文の errno（58 は NOTSUP）まで
            fun add(reason: String, vararg places: Pair<String, String>) =
                differAt(reason, null, places.associate { (name, at) -> "rust/$name" to "$name.rs:$at" })
            add(
                "シンボリックリンクがない（ADR 0051・0071）",
                "nofollow_errors" to "10:53: creating a symlink: Errno { code: 58,",
                "path_exists" to "31:56: create symlink: Errno { code: 58,",
                "path_symlink_trailing_slashes" to "8:9: expected errno NOENT; got NOTSUP",
                "readlink" to "10:53: creating a symlink: Errno { code: 58,",
                "symlink_create" to "12:53: creating a symlink: Errno { code: 58,",
                "symlink_filestat" to "34:51: creating symlink to a file: Errno { code: 58,",
            )
            add("ハードリンクがない（ADR 0051・0071）", "path_link" to "89:10: creating a link in the same directory: Errno { code: 58,")
            // 落ちるのは TRUNC より後の、権利を減らす呼び出し。TRUNC が崩れると手前で落ちて、場所が合わなくなる
            add(
                "fd_fdstat_set_rights は NOTSUP（ADR 0070）",
                "truncation_rights" to "46:18: droping fd_filestat_set_size inheriting right on a directory: Errno { code: 58,",
            )
        },
    )
}

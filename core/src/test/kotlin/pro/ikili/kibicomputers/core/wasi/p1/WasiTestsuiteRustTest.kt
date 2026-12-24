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
            fun add(reason: String, vararg names: String) = differ(reason, null, names.map { "rust/$it" })
            add(
                "シンボリックリンクがない（ADR 0051・0071）",
                "nofollow_errors", "path_exists", "path_symlink_trailing_slashes", "readlink", "symlink_create", "symlink_filestat",
            )
            add("ハードリンクがない（ADR 0051・0071）", "path_link")
            // TRUNC そのものは通る（VfsTest・WasiP1PathTest が守る）。その後の、権利を減らす呼び出しで落ちる
            add("fd_fdstat_set_rights は NOTSUP（ADR 0070）", "truncation_rights")
        },
    )
}

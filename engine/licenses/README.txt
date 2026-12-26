This jar is a repackaged copy of third-party software, made for the KiBi Computers mod.
It has no source code of its own.

Changes from the original jars:
- The packages were renamed: run.endive -> pro.ikili.kibicomputers.engine.endive and
  org.objectweb.asm -> pro.ikili.kibicomputers.engine.asm (also in strings and resource paths).
- The logger name "endive" was changed to "kibicomputers.endive".
- The system properties that Endive reads were renamed: endive.* -> kibicomputers.endive.*
  (keys that start with run.endive follow the package rename). Properties set for the original
  Endive have no effect on this copy.
- The jars were merged into one. module-info.class and the original manifests were dropped.

Contents:
- Endive 1.3.1 (runtime, wasm, compiler, wasi, wasm-tools, log)
  https://github.com/bytecodealliance/endive
  Apache License 2.0. See endive/LICENSE and endive/NOTICE.
- ASM 9.11.1 (asm, asm-tree, asm-analysis, asm-commons, asm-util)
  https://asm.ow2.io/
  BSD-3-Clause. See asm/LICENSE.txt.
- wasm-tools 1.256.0, inside the wasm-tools part of Endive as compiled classes
  https://github.com/bytecodealliance/wasm-tools
  Apache-2.0 WITH LLVM-exception OR Apache-2.0 OR MIT. See the files in wasm-tools/;
  wasm-tools/RUST-THIRD-PARTY.txt covers the Rust crates in it.

The other THIRD-PARTY.txt files are the dependency lists that Endive ships in each jar.

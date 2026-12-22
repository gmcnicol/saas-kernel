# Third-party and historical licences

The maintainer-owned SaaS Kernel is distributed under MIT for new releases
starting with 0.3.4. Previously released artefacts retain their original
licence and notices.

The Maven Wrapper and the Cedar-derived native implementation/patch
(`kernel/native`, including the Apache-licensed Cedar modifications) retain
their applicable Apache-2.0 notices and terms. See `LICENSE-APACHE` and the
existing upstream notices and source headers. The native Cargo crate retains
its Apache-2.0 licence declaration; it is not silently relicensed.

Third-party dependencies, including statically linked native dependencies,
retain their respective upstream licences. Before publishing, verify that the
distribution contains all required copyright, licence and notice material
for the exact locked dependencies, including Cedar and the Rust dependencies.
A successful build is not evidence that this licence review has passed.

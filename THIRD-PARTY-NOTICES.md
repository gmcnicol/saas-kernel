# SaaS Kernel distribution notices

The MIT License in `LICENSE` covers maintainer-owned SaaS Kernel material
from 0.4.0, except where separately licensed below. Previously released
artifacts retain their original terms and notices. This does not relicense
third-party material. See `LICENSE-APACHE` for the Apache License, Version 2.0.

## Source distribution

The [Maven Wrapper](https://github.com/apache/maven-wrapper) scripts and
wrapper JAR (3.3.4) remain under Apache-2.0. Keep their source headers and
the JAR's `META-INF/LICENSE` and `META-INF/NOTICE`:

    Maven Wrapper Jar
    Copyright 2013-2025 The Apache Software Foundation

    This product includes software developed at
    The Apache Software Foundation (http://www.apache.org/).

## Runtime native distribution (Linux x86_64)

Copyright Cedar Contributors

The `kernel-cedar` bridge, [Cedar](https://github.com/cedar-policy/cedar/tree/09e21d967f1da2cf2abbe1e0b0b2067b41867735)
and the Kernel modifications to Cedar remain under Apache-2.0. Kernel changed
condition preparation, entity storage and schema Action indexing; see the
file-by-file `prepared-condition.patch`. The runtime includes the patch,
bridge source, build script, Cargo.lock and exact build identity under
`META-INF/saas-kernel/native/`. Cedar Java is a separate Maven dependency.

The runtime, its sources and Javadoc include these additional files:

- `META-INF/NATIVE-NOTICES.txt`: the 176-package lock inventory, Cedar's
  LICENSE, NOTICE and THIRD_PARTY_LICENSES.txt from the pinned commit, the
  selected crates' licence, copyright and notice files from checksum-verified
  crates.io archives, and Rust standard library licence texts.
- `META-INF/COPYRIGHT-library.html`: upstream standard library attributions
  from the same pinned Rust 1.90.0 image used to compile the bridge.

The Linux normal/build graph includes the bridge, four Cedar packages and
103 registry packages. The other 68 lock entries are not selected. This is
an inclusive build inventory, not a claim that every tool is linked.
`kernel/native/NOTICE` records the graph; `kernel/native/notices.py` collects
the texts offline after the native build (Python 3.11+). Recheck the graph,
terms and notice contents before changing inputs, targets or toolchains.

For alternative terms (`OR` or Cargo's historical `/`), this distribution
uses Apache-2.0 where offered, otherwise MIT. This includes the Apache-2.0
option for `cesu8`, `jni-sys-macros` and `rustc_lexer` which do not ship
standalone Apache licence files; see `LICENSE-APACHE`. Copyright 2012-2014
The Rust Project Developers and Eric Kidd (`cesu8`). Additional terms,
including Unicode data notices and the LLVM exception for `ar_archive_writer`,
are retained. Shipping alternative texts does not remove upstream choices.

## Other artifacts

Maven dependencies are resolved separately and retain their own terms. The
build-only plugin and test-only contract do not bundle the native library.
Javadoc includes the JDK doclet's own `legal/` material. The inventory and
build checks are engineering evidence, not legal or publication approval.

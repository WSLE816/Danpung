# 저작권과 출처

단풍은 국내형 Gen5W 순정 파일을 패치 입력으로 사용합니다. 버전별 검증 조합은 [포팅 안내](docs/PORTING_KO.md)에 정리했습니다. 순정 바이너리와 OEM 서비스의 권리는 원저작자에게 있습니다. 단풍은 HMG Leafia Plus의 무선 프로젝션 작업을 바탕으로 차종별 프로필, 관리 앱, 연결 정책 및 Rust 모듈을 개발했습니다. 각 파일의 라이선스와 고정 리비전별 출처를 따릅니다. [HMG Leafia Plus](https://github.com/VysseCodes/HMG-Leafia-Plus) · [파일별 출처와 배포 조건](THIRD_PARTY.md)

NEMESIS(`1.17.2+` LivePatch 실행 환경)와 커뮤니티 패키지 Enable Wireless Features 및 Turn-by-Turn Guidance for Phone Projection의 저작권은 xwtk와 해당 기여자에게 있습니다. 해당 부분과 NEMESIS 1.17.2에서 가져온 `porter` 소스의 라이선스는 AGPL-3.0입니다. [NEMESIS](https://github.com/xwtk/hmg_nemesis)

CarPlay Ultra-Lite의 공조·테마 구현과 차량 상태 데이터는 LIVI를 기반으로 합니다. Copyright (C) 2025–2026 Lasse Heitgres. GPL-3.0-or-later 및 제7조 (b)의 저작자 표시를 유지합니다.

Based on LIVI by Lasse Heitgres (https://github.com/f-io/LIVI)

Android Auto Car Control 메시지의 필드 정의는 open-android-auto의 공개 분석을 참고했습니다. 해당 프로젝트는 aasdk를 기반으로 합니다. Copyright (C) 2018 f1x.studio (Michal Szwaj). [open-android-auto](https://github.com/mrmees/open-android-auto)

CarPlay 회전 지시 처리에는 Isaac Wisdom의 기여가 있습니다. 소스 전환 기능의 출처는 Bryan Lieberman(VysseCodes)과 해당 프로젝트 기여자입니다. W-Floyd의 프로젝트 지원에 감사드립니다. [프로젝션 소스 전환 기여](https://github.com/VysseCodes/HMG-Leafia-Plus/pull/95)

단풍의 무선 연결 정책은 enhanced.projection 및 Open-HMG의 공개된 동작 설명을 참고했습니다. 차종별 프로필은 HMG-API의 지점별 매핑과 HMG Leafia Plus 및 gen5w-Evergreen의 파일 식별 방식을 참고했습니다. [Open-HMG](https://github.com/Open-HMG/HMG-API) · [gen5w-Evergreen](https://github.com/zpoon/gen5w-Evergreen)

`[patch.1]` AA 수신기(`libautoreceiver_infobank.so`)는 r5부터 Open-HMG의 무선 프로젝션 모듈이 제공하는 V039 TBT 구간을 사용한다. 원 저작물은 NEMESIS `projection.tbt`에서 유래했다. 단풍은 이 구간을 자체 UTF-8 및 전송 어셈블리와 함께 링크한다. 이 구간에는 Open-HMG 모듈의 AGPL-3.0과 원 저작자 고지가 적용된다. Rust AA 모듈 `libDAA.so`는 별도 파일(GPL-3.0-or-later)이며 AA 수신기는 프로세스 내 Micro-ABI v2 함수표로만 이 모듈을 호출한다. 이 AGPL 구간에서 `src/d-native/`로 복사한 코드는 0바이트이다. [상위 소스와 고정 리비전](https://github.com/Open-HMG/hmgapi-wireless-cp-aa/tree/23c564fb09d9951d2c81e1fe599bf1cd058918fb) · [AGPL-3.0](LICENSES/AGPL-3.0.txt)

Copyright (C) shilapi [xcertplay]. Copyright (C) shihabal3amri [DiPlay] 및 기여자. xcertplay에서 유래해 DiPlay에서 수정된 코드를 Rust로 번역한 `third_party/diplay-derived/`에는 GNU GPL 제3판(GPL-3.0-only)이 적용된다. 이 코드를 정적 링크한 `libDCarPlay.so` 및 이를 포함하는 단풍 설치 USB ZIP 전체의 실효 배포 조건은 GPL-3.0-only이다. `src/d-native/`의 단풍 고유 소스 파일에는 GPL-3.0-or-later가 적용된다. [번역 범위 및 원저작자 고지](third_party/diplay-derived/NOTICE.md) · [GNU GPL 제3판 전문](third_party/diplay-derived/LICENSE)

설치 USB ZIP은 경량 배포를 위해 별도의 `source/` 트리를 동봉하지 않으며, 네이티브 패치 5종의 대응 소스와 독립 빌드 명세, Rust 작업공간·번역 코드·고정 의존성 목록·링커 스크립트·빌드 도구·고지를 포함한 전체 대응 소스는 단풍 공개 저장소(동일 버전·커밋)에서 제공한다. 각 설치 ZIP의 `BUILD_RECEIPT.json`에 해당 버전·커밋 식별자를 기록한다. [대응 소스 목록과 독립 빌드 명세](tools/outer_sources.py)

## Rust 실행기와 정적 링크 구성요소

차량용 실행기는 Rust 1.98.1 표준 라이브러리, musl 및 다음 Cargo.lock 구성요소를 사용합니다. [Rust 1.98.1 저작권 고지](https://github.com/rust-lang/rust/blob/1.98.1/COPYRIGHT) · [같은 버전의 라이선스 원문](https://github.com/rust-lang/rust/tree/1.98.1/LICENSES)

### Rust 표준 라이브러리 및 libc 0.2.177

Copyright (c) The Rust Project Contributors

~~~~text
Copyright (c) 2014-2020 The Rust Project Developers

Permission is hereby granted, free of charge, to any
person obtaining a copy of this software and associated
documentation files (the "Software"), to deal in the
Software without restriction, including without
limitation the rights to use, copy, modify, merge,
publish, distribute, sublicense, and/or sell copies of
the Software, and to permit persons to whom the Software
is furnished to do so, subject to the following
conditions:

The above copyright notice and this permission notice
shall be included in all copies or substantial portions
of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF
ANY KIND, EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED
TO THE WARRANTIES OF MERCHANTABILITY, FITNESS FOR A
PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT
SHALL THE AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY
CLAIM, DAMAGES OR OTHER LIABILITY, WHETHER IN AN ACTION
OF CONTRACT, TORT OR OTHERWISE, ARISING FROM, OUT OF OR
IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER
DEALINGS IN THE SOFTWARE.
~~~~

### md5 0.7.0

~~~~text
# License

The project is dual licensed under the terms of the Apache License, Version 2.0,
and the MIT License. You may obtain copies of the two licenses at

* https://www.apache.org/licenses/LICENSE-2.0 and
* https://opensource.org/licenses/MIT, respectively.

The following two notices apply to every file of the project.

## The Apache License

```
Copyright 2015–2019 The md5 Developers

Licensed under the Apache License, Version 2.0 (the “License”); you may not use
this file except in compliance with the License. You may obtain a copy of the
License at

    http://www.apache.org/licenses/LICENSE-2.0

Unless required by applicable law or agreed to in writing, software distributed
under the License is distributed on an “AS IS” BASIS, WITHOUT WARRANTIES OR
CONDITIONS OF ANY KIND, either express or implied. See the License for the
specific language governing permissions and limitations under the License.
```

## The MIT License

```
Copyright 2015–2019 The md5 Developers

Permission is hereby granted, free of charge, to any person obtaining a copy of
this software and associated documentation files (the “Software”), to deal in
the Software without restriction, including without limitation the rights to
use, copy, modify, merge, publish, distribute, sublicense, and/or sell copies of
the Software, and to permit persons to whom the Software is furnished to do so,
subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED “AS IS”, WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY, FITNESS
FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR
COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER LIABILITY, WHETHER
IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM, OUT OF OR IN
CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.
```
~~~~

### miniz_oxide 0.8.9

~~~~text
MIT License

Copyright 2013-2014 RAD Game Tools and Valve Software
Copyright 2010-2014 Rich Geldreich and Tenacious Software LLC
Copyright (c) 2017 Frommi
Copyright (c) 2017-2024 oyvindln


Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
~~~~

### adler2 2.0.1

~~~~text
Copyright (C) Jonas Schievink <jonasschievink@gmail.com>

Permission to use, copy, modify, and/or distribute this software for
any purpose with or without fee is hereby granted.

THE SOFTWARE IS PROVIDED "AS IS" AND THE AUTHOR DISCLAIMS ALL WARRANTIES
WITH REGARD TO THIS SOFTWARE INCLUDING ALL IMPLIED WARRANTIES OF
MERCHANTABILITY AND FITNESS. IN NO EVENT SHALL THE AUTHOR BE LIABLE FOR
ANY SPECIAL, DIRECT, INDIRECT, OR CONSEQUENTIAL DAMAGES OR ANY DAMAGES
WHATSOEVER RESULTING FROM LOSS OF USE, DATA OR PROFITS, WHETHER IN
AN ACTION OF CONTRACT, NEGLIGENCE OR OTHER TORTIOUS ACTION, ARISING OUT
OF OR IN CONNECTION WITH THE USE OR PERFORMANCE OF THIS SOFTWARE.
~~~~

### musl

~~~~text
musl as a whole is licensed under the following standard MIT license:

----------------------------------------------------------------------
Copyright © 2005-2020 Rich Felker, et al.

Permission is hereby granted, free of charge, to any person obtaining
a copy of this software and associated documentation files (the
"Software"), to deal in the Software without restriction, including
without limitation the rights to use, copy, modify, merge, publish,
distribute, sublicense, and/or sell copies of the Software, and to
permit persons to whom the Software is furnished to do so, subject to
the following conditions:

The above copyright notice and this permission notice shall be
included in all copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND,
EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF
MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT.
IN NO EVENT SHALL THE AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY
CLAIM, DAMAGES OR OTHER LIABILITY, WHETHER IN AN ACTION OF CONTRACT,
TORT OR OTHERWISE, ARISING FROM, OUT OF OR IN CONNECTION WITH THE
SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.
----------------------------------------------------------------------

Authors/contributors include:

A. Wilcox
Ada Worcester
Alex Dowad
Alex Suykov
Alexander Monakov
Andre McCurdy
Andrew Kelley
Anthony G. Basile
Aric Belsito
Arvid Picciani
Bartosz Brachaczek
Benjamin Peterson
Bobby Bingham
Boris Brezillon
Brent Cook
Chris Spiegel
Clément Vasseur
Daniel Micay
Daniel Sabogal
Daurnimator
David Carlier
David Edelsohn
Denys Vlasenko
Dmitry Ivanov
Dmitry V. Levin
Drew DeVault
Emil Renner Berthing
Fangrui Song
Felix Fietkau
Felix Janda
Gianluca Anzolin
Hauke Mehrtens
He X
Hiltjo Posthuma
Isaac Dunham
Jaydeep Patil
Jens Gustedt
Jeremy Huntwork
Jo-Philipp Wich
Joakim Sindholt
John Spencer
Julien Ramseier
Justin Cormack
Kaarle Ritvanen
Khem Raj
Kylie McClain
Leah Neukirchen
Luca Barbato
Luka Perkov
M Farkas-Dyck (Strake)
Mahesh Bodapati
Markus Wichmann
Masanori Ogino
Michael Clark
Michael Forney
Mikhail Kremnyov
Natanael Copa
Nicholas J. Kain
orc
Pascal Cuoq
Patrick Oppenlander
Petr Hosek
Petr Skocik
Pierre Carrier
Reini Urban
Rich Felker
Richard Pennington
Ryan Fairfax
Samuel Holland
Segev Finer
Shiz
sin
Solar Designer
Stefan Kristiansson
Stefan O'Rear
Szabolcs Nagy
Timo Teräs
Trutz Behn
Valentin Ochs
Will Dietz
William Haddon
William Pitcock

Portions of this software are derived from third-party works licensed
under terms compatible with the above MIT license:

The TRE regular expression implementation (src/regex/reg* and
src/regex/tre*) is Copyright © 2001-2008 Ville Laurikari and licensed
under a 2-clause BSD license (license text in the source files). The
included version has been heavily modified by Rich Felker in 2012, in
the interests of size, simplicity, and namespace cleanliness.

Much of the math library code (src/math/* and src/complex/*) is
Copyright © 1993,2004 Sun Microsystems or
Copyright © 2003-2011 David Schultz or
Copyright © 2003-2009 Steven G. Kargl or
Copyright © 2003-2009 Bruce D. Evans or
Copyright © 2008 Stephen L. Moshier or
Copyright © 2017-2018 Arm Limited
and labelled as such in comments in the individual source files. All
have been licensed under extremely permissive terms.

The ARM memcpy code (src/string/arm/memcpy.S) is Copyright © 2008
The Android Open Source Project and is licensed under a two-clause BSD
license. It was taken from Bionic libc, used on Android.

The AArch64 memcpy and memset code (src/string/aarch64/*) are
Copyright © 1999-2019, Arm Limited.

The implementation of DES for crypt (src/crypt/crypt_des.c) is
Copyright © 1994 David Burren. It is licensed under a BSD license.

The implementation of blowfish crypt (src/crypt/crypt_blowfish.c) was
originally written by Solar Designer and placed into the public
domain. The code also comes with a fallback permissive license for use
in jurisdictions that may not recognize the public domain.

The smoothsort implementation (src/stdlib/qsort.c) is Copyright © 2011
Valentin Ochs and is licensed under an MIT-style license.

The x86_64 port was written by Nicholas J. Kain and is licensed under
the standard MIT terms.

The mips and microblaze ports were originally written by Richard
Pennington for use in the ellcc project. The original code was adapted
by Rich Felker for build system and code conventions during upstream
integration. It is licensed under the standard MIT terms.

The mips64 port was contributed by Imagination Technologies and is
licensed under the standard MIT terms.

The powerpc port was also originally written by Richard Pennington,
and later supplemented and integrated by John Spencer. It is licensed
under the standard MIT terms.

All other files which have no copyright comments are original works
produced specifically for use as part of this library, written either
by Rich Felker, the main author of the library, or by one or more
contibutors listed above. Details on authorship of individual files
can be found in the git version control history of the project. The
omission of copyright and license comments in each file is in the
interest of source tree size.

In addition, permission is hereby granted for all public header files
(include/* and arch/*/bits/*) and crt files intended to be linked into
applications (crt/*, ldso/dlstart.c, and arch/*/crt_arch.h) to omit
the copyright notice and permission notice otherwise required by the
license, and to use these files without any requirement of
attribution. These files include substantial contributions from:

Bobby Bingham
John Spencer
Nicholas J. Kain
Rich Felker
Richard Pennington
Stefan Kristiansson
Szabolcs Nagy

all of whom have explicitly granted such permission.

This file previously contained text expressing a belief that most of
the files covered by the above exception were sufficiently trivial not
to be subject to copyright, resulting in confusion over whether it
negated the permissions granted in the license. In the spirit of
permissive licensing, and of not having licensing issues being an
obstacle to adoption, that text has been removed.
~~~~

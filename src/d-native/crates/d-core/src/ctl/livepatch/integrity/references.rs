// SPDX-License-Identifier: GPL-3.0-or-later
// Generated with python -I -B tools/stock_references.py --write.
// Diagnostic labels only. These do not select or authorize any patch.
pub(super) struct Reference {
    pub(super) field: &'static str,
    pub(super) target: &'static str,
    pub(super) groups: &'static [(&'static str, &'static str)],
}

#[rustfmt::skip]
pub(super) const VEHICLES: &[(&str, &str, &[&str])] = &[
    ("NEEV.V039", "neev_kr", &["ECOHMC.KOR.0000.V039.001.260902", "ECOHMC.KOR.S5W_M.V039.001.260902", "NEEV.KOR.0000.V039.001.260902", "NEEV.KOR.S5W_M.V039.001.260902"]),
    ("AX1.V039", "ax1_kr", &["AX1.KOR.0000.V039.001.260902", "AX1.KOR.S5W_M.V039.001.260902", "HYUNDAI.KOR.0000.V039.001.260902", "HYUNDAI.KOR.S5W_M.V039.001.260902"]),
    ("NX4.V039", "nx4_kr", &["NX4.KOR.0000.V039.001.260902", "NX4.KOR.S5W_M.V039.001.260902", "HYUNDAI.KOR.0000.V039.001.260902", "HYUNDAI.KOR.S5W_M.V039.001.260902"]),
    ("CEEV.V039", "ceev_kr", &["CEEV.KOR.0000.V039.001.260902", "CEEV.KOR.S5W_M.V039.001.260902", "ECOHMCSE.KOR.0000.V039.001.260902", "ECOHMCSE.KOR.S5W_M.V039.001.260902"]),
    ("NEEV.V040", "neev_kr", &["ECOHMC.KOR.0000.V040.001.261103", "ECOHMC.KOR.S5W_M.V040.001.261103", "NEEV.KOR.0000.V040.001.261103", "NEEV.KOR.S5W_M.V040.001.261103"]),
    ("AX1.V040", "ax1_kr", &["AX1.KOR.0000.V040.001.261103", "AX1.KOR.S5W_M.V040.001.261103", "HYUNDAI.KOR.0000.V040.001.261103", "HYUNDAI.KOR.S5W_M.V040.001.261103"]),
    ("NX4.V040", "nx4_kr", &["NX4.KOR.0000.V040.001.261103", "NX4.KOR.S5W_M.V040.001.261103", "HYUNDAI.KOR.0000.V040.001.261103", "HYUNDAI.KOR.S5W_M.V040.001.261103"]),
    ("CVEV.V040", "cvev_kr", &["CVEV.KOR.0000.V040.001.261103", "CVEV.KOR.S5W_M.V040.001.261103", "ECOKMC.KOR.0000.V040.001.261103", "ECOKMC.KOR.S5W_M.V040.001.261103"]),
    ("CEEV.V040", "ceev_kr", &["CEEV.KOR.0000.V040.001.261103", "CEEV.KOR.S5W_M.V040.001.261103", "ECOHMCSE.KOR.0000.V040.001.261103", "ECOHMCSE.KOR.S5W_M.V040.001.261103"]),
];

#[rustfmt::skip]
pub(super) const FILES: &[Reference] = &[
    Reference {
        field: "stock_aa_receiver",
        target: "/system/lib/libautoreceiver_infobank.so",
        groups: &[
            ("48ee793af8b86052503b8c952b034731", "AX1.V039,CVEV.V040,NEEV.V039,NX4.V039"),
            ("7f8fbddd1622690bc259dfeb730ccd64", "AX1.V040,NX4.V040"),
            ("c4fbccdf63f7d823f24010afec43c937", "NEEV.V040"),
            ("dbfe7bd2e36152a50f97fed612cf6326", "CEEV.V039,CEEV.V040"),
        ],
    },
    Reference {
        field: "stock_gpm",
        target: "/system/app/HKMC_GPM.odex",
        groups: &[
            ("1bd9acdeafe28104331e665e774d46dd", "CEEV.V040"),
            ("1e7d0da395b983d8c05a8c4df9f74898", "NEEV.V040"),
            ("24889def8c0cd3a081140ca44b0eec73", "CEEV.V039"),
            ("857a0bc2100c89ae81db9f09b4ddad67", "AX1.V039,NX4.V039"),
            ("8a7c2ec8ad85d761ed199dc3500d5239", "AX1.V040,NX4.V040"),
            ("c38a7fd61f90973625401501215375db", "NEEV.V039"),
            ("f22d670cbf4106482c7479879e12115c", "CVEV.V040"),
        ],
    },
    Reference {
        field: "stock_phone_projection",
        target: "/system/app/PhoneProjection.odex",
        groups: &[
            ("05894855ed1d75c1d9886bb96a494db6", "CEEV.V039"),
            ("14c41dbd972b437d82c226295bf1dae9", "NEEV.V039"),
            ("256b1e9ca1361e006d28bd829239e741", "AX1.V039,NX4.V039"),
            ("540308804e2103c2a5d930e20f387310", "AX1.V040,NX4.V040"),
            ("8db617ca4f01e8a0996a07e05d4b1f81", "CVEV.V040"),
            ("9958b4416a0252db10bdb58f23de65ef", "NEEV.V040"),
            ("e76aadde954133a329c74133a4e974bb", "CEEV.V040"),
        ],
    },
    Reference {
        field: "stock_iap2",
        target: "/system/app/Iap2ServerApp.odex",
        groups: &[
            ("00a848b1e678dec7a97770db94542268", "CEEV.V040,NEEV.V040"),
            ("2682d8cc9b34e6f1370325ed6a0cc1c3", "AX1.V040,NX4.V040"),
            ("438a3ec10811ecd8c18aca1c72e36b0b", "CVEV.V040"),
            ("a672fd0e0070414f2eb70a2807117a6f", "CEEV.V039,NEEV.V039"),
            ("ca4df8f1034fa3991b4ea7c38d3e10c7", "AX1.V039,NX4.V039"),
        ],
    },
    Reference {
        field: "stock_dipo",
        target: "/system/app/HKMC_DiPO.odex",
        groups: &[
            ("3b26cdcbf3c43f75623311f2bdfc3471", "NEEV.V039"),
            ("4f7cd19e3be8889edd58c047374748c2", "CEEV.V039"),
            ("68149781ee02dda1bb1fd3ee5d9f999a", "NEEV.V040"),
            ("70ac09efa2ee0db4c31df79b23460463", "AX1.V039,NX4.V039"),
            ("db179d5bf558dffdead827ca0fba8528", "CVEV.V040"),
            ("e85a24a410ecd7797baac6e7bdfb9460", "CEEV.V040"),
            ("f8265ab09aa075bd5c998d76f65104cf", "AX1.V040,NX4.V040"),
        ],
    },
    Reference {
        field: "stock_navi",
        target: "/system/app/HKMC_Navi_ExSL.odex",
        groups: &[
            ("0577ce2745f517be30d08608483f180b", "CEEV.V040"),
            ("39d7a50631a5e5e6596c8fb7f1958ec4", "AX1.V040,NX4.V040"),
            ("8b0ec52f5cc5914f4aba53d1d7800c32", "CEEV.V039"),
            ("8d6fa29fb222b1bb75f8fdbc3aab48eb", "NEEV.V039"),
            ("9e1dcc238308344f81626396782d55f8", "CVEV.V040"),
            ("a894e2e5f4e2c298ee5d528e1d7471fc", "NEEV.V040"),
            ("d744dd0c57446003179b43890b15cc0e", "AX1.V039,NX4.V039"),
        ],
    },
    Reference {
        field: "stock_bluetooth",
        target: "/system/app/Bluetooth.odex",
        groups: &[
            ("0de7160346c36929b8bd97c5872ff34a", "AX1.V040,NX4.V040"),
            ("182255457aab7fd1eb4871643d2c83c8", "AX1.V039,NX4.V039"),
            ("294f862fb82fb52c7480d5bb0a8ea8e0", "NEEV.V040"),
            ("2a3b57b2e093af7c0fa15fe9459fec87", "NEEV.V039"),
            ("3f905b00d2d9099444fab84e29bc8b5b", "CEEV.V040"),
            ("6ec8cedcca826b1cfc0d84cabc472d2e", "CEEV.V039"),
            ("e4e5e8d4a6e35d853c3462843f22cfa4", "CVEV.V040"),
        ],
    },
    Reference {
        field: "stock_bt_settings",
        target: "/system/app/HKMC_BtSettings.odex",
        groups: &[
            ("03f8ac74df0b82c8f7329b5f85f427bb", "AX1.V039,NX4.V039"),
            ("8f8ab17a340a151f27449de50f218764", "CEEV.V039"),
            ("9ef784b6f643196271de4bee5cad44c1", "CEEV.V040"),
            ("d8b8a2e6c948700f839510e514664223", "NEEV.V040"),
            ("dc56bcfe68ceb54371ce7e08c1153cad", "NEEV.V039"),
            ("e75198399d1605baba6d82e565487631", "AX1.V040,NX4.V040"),
            ("fea70ef16ae19c758e70bb68881f525b", "CVEV.V040"),
        ],
    },
    Reference {
        field: "stock_iap2_session",
        target: "/system/lib/libiap2session.so",
        groups: &[
            ("fc7cb675b46a44bd893a1edc054c5e71", "AX1.V039,AX1.V040,CEEV.V039,CEEV.V040,CVEV.V040,NEEV.V039,NEEV.V040,NX4.V039,NX4.V040"),
        ],
    },
    Reference {
        field: "stock_cp_core",
        target: "/system/lib/libCarPlayCore.so",
        groups: &[
            ("ef49c09b7ab5eb72298f9973443b66b3", "AX1.V039,AX1.V040,CEEV.V039,CEEV.V040,CVEV.V040,NEEV.V039,NEEV.V040,NX4.V039,NX4.V040"),
        ],
    },
    Reference {
        field: "stock_cp_audio",
        target: "/system/lib/libCarPlayAudio.so",
        groups: &[
            ("2b748bf85652b683abfbc4ce55db3efa", "AX1.V039,AX1.V040,CEEV.V039,CEEV.V040,CVEV.V040,NEEV.V039,NEEV.V040,NX4.V039,NX4.V040"),
        ],
    },
    Reference {
        field: "stock_cp_utils",
        target: "/system/lib/libCarPlayUtils.so",
        groups: &[
            ("e85385d70194efe82cc8a6d0f66f5115", "AX1.V039,AX1.V040,CEEV.V039,CEEV.V040,CVEV.V040,NEEV.V039,NEEV.V040,NX4.V039,NX4.V040"),
        ],
    },
    Reference {
        field: "stock_feature",
        target: "/system/onebin/*/featurexml.cfg",
        groups: &[
            ("57a8e4c56c96c64f62db3387fbafbfdc", "AX1.V039,AX1.V040"),
            ("6c739ea46c2ad67bd863c37fcee8902b", "CEEV.V039,CEEV.V040,NEEV.V039,NEEV.V040"),
            ("75dc66816f09cab802caade384303431", "CVEV.V040"),
            ("8970d99914113b248381750c48a325b8", "NX4.V039,NX4.V040"),
        ],
    },
];

#[rustfmt::skip]
pub(super) const UNCHANGED_UTILS: &[(&str, &str, u64)] = &[
    ("e85385d70194efe82cc8a6d0f66f5115", "8bbb98a853748654e802a473bce5e79fd9bd9d04f26270262c2c8edca6545787", 469316),
];

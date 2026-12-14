// SPDX-License-Identifier: GPL-3.0-or-later
package com.hkmc.cluster;

import kr.danpung.dtbt.DTbtFixture;

public final class NavigationCluster extends DTbtFixture.Wrapper {
    public NavigationCluster(android.content.Context context) { super(context); }
    public static final class NaviTbtTrapInfo extends DTbtFixture.Wrapper.NaviTbtTrapInfo { }
    public void updateTBTTrapInfoNew(NaviTbtTrapInfo value) { throw new AssertionError(); }
}

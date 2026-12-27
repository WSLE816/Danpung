// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.cpc;

import java.util.Arrays;

/** Bind the actual DiPO codec before loading any product or test class. */
public final class HostCarPlayRunner {
    public static void main(String[] args) throws Exception {
        System.load(args[0]);
        Class.forName(args[1]).getMethod("main", String[].class)
                .invoke(null, (Object) Arrays.copyOfRange(args, 2, args.length));
    }
}

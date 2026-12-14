// SPDX-License-Identifier: GPL-3.0-or-later
package android.net;

public final class LocalSocketAddress {
    public enum Namespace { ABSTRACT }
    final String name;
    final Namespace space;

    public LocalSocketAddress(String value, Namespace namespace) {
        name = value;
        space = namespace;
    }
}

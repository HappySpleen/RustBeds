package me.happy.rustbeds;

import java.lang.reflect.Proxy;
import org.bukkit.command.CommandSender;
import org.bukkit.permissions.PermissibleBase;
import org.bukkit.permissions.ServerOperator;

final class AdminPermissionPolicyChecks {
    static void run(RustBeds plugin) {
        Boolean[] assignments = {null, Boolean.FALSE, Boolean.TRUE};
        for (boolean operator : new boolean[] {false, true}) {
            var permissions = new PermissibleBase(new ServerOperator() {
                @Override
                public boolean isOp() {
                    return operator;
                }

                @Override
                public void setOp(boolean value) {
                    throw new UnsupportedOperationException();
                }
            });
            CommandSender sender = (CommandSender) Proxy.newProxyInstance(
                    CommandSender.class.getClassLoader(), new Class<?>[] {CommandSender.class},
                    (proxy, method, args) -> switch (method.getName()) {
                        case "hasPermission" -> permissions.hasPermission((String) args[0]);
                        case "isPermissionSet" -> permissions.isPermissionSet((String) args[0]);
                        case "isOp" -> permissions.isOp();
                        default -> throw new UnsupportedOperationException(method.getName());
                    });

            try {
                for (Boolean current : assignments) {
                    for (Boolean legacy : assignments) {
                        var attachment = permissions.addAttachment(plugin);
                        try {
                            if (current != null) {
                                attachment.setPermission(RustBeds.ADMIN_PERMISSION, current);
                            }
                            if (legacy != null) {
                                attachment.setPermission(RustBeds.LEGACY_ADMIN_PERMISSION, legacy);
                            }
                            boolean expected = current == null ? operator || Boolean.TRUE.equals(legacy) : current;
                            if (plugin.hasAdminPermission(sender) != expected) {
                                throw new AssertionError("Expected admin access=" + expected + " for op=" + operator
                                        + ", current=" + current + ", legacy=" + legacy);
                            }
                        } finally {
                            permissions.removeAttachment(attachment);
                        }
                    }
                }
            } finally {
                permissions.clearPermissions();
            }
        }
    }
}

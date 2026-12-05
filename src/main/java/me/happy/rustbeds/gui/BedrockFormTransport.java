package me.happy.rustbeds.gui;

import me.happy.rustbeds.gui.BedrockMenus.Delivery;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.geysermc.api.connection.Connection;
import org.geysermc.floodgate.api.FloodgateApi;
import org.geysermc.geyser.api.GeyserApi;
import org.geysermc.geyser.api.connection.GeyserConnection;

import java.lang.reflect.Method;
import java.util.List;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.IntConsumer;

record BedrockFormTransport(Class<?> apiType, Object api, UUID target, Runnable close, Consumer<Throwable> onFailure) {
    private static final String CUMULUS = "org.geysermc.cumulus.";

    private static final ClassValue<FormApi> FORM_APIS = new ClassValue<>() {
        @Override
        protected FormApi computeValue(Class<?> apiType) {
            try {
                ClassLoader loader = apiType.getClassLoader();
                Class<?> builder = loader.loadClass(CUMULUS + "form.util.FormBuilder");
                Method build = builder.getMethod("build");
                Method simple = loader.loadClass(CUMULUS + "form.SimpleForm").getMethod("builder");
                Method custom = loader.loadClass(CUMULUS + "form.CustomForm").getMethod("builder");
                Class<?> imageType = loader.loadClass(CUMULUS + "util.FormImage$Type");
                return new FormApi(findSendMethod(apiType, build.getReturnType()), builder.getMethod("title", String.class),
                        builder.getMethod("validResultHandler", Consumer.class),
                        builder.getMethod("closedOrInvalidResultHandler", Runnable.class), build,
                        simple, simple.getReturnType().getMethod("content", String.class),
                        simple.getReturnType().getMethod("button", String.class),
                        simple.getReturnType().getMethod("button", String.class, imageType, String.class),
                        imageType.getField("PATH").get(null),
                        loader.loadClass(CUMULUS + "response.SimpleFormResponse").getMethod("clickedButtonId"),
                        custom, custom.getReturnType().getMethod("input", String.class, String.class, String.class),
                        loader.loadClass(CUMULUS + "response.CustomFormResponse").getMethod("asInput", int.class));
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException("Cannot bind the Bedrock form API for " + apiType.getName(), e);
            }
        }
    };

    private static Method findSendMethod(Class<?> apiType, Class<?> form) throws NoSuchMethodException {
        try {
            return apiType.getMethod("sendForm", form);
        } catch (NoSuchMethodException ignored) {
            return apiType.getMethod("sendForm", UUID.class, form);
        }
    }

    static Lookup find(UUID playerId, BiConsumer<String, Throwable> onFailure) {
        boolean failed = false;
        try {
            if (Bukkit.getPluginManager().isPluginEnabled("Geyser-Spigot")) {
                BedrockFormTransport client = findGeyser(playerId, failure -> onFailure.accept("Geyser-Spigot", failure));
                if (client != null) {
                    return new Lookup(client, false);
                }
            }
        } catch (RuntimeException | LinkageError e) {
            onFailure.accept("Geyser-Spigot", e);
            failed = true;
        }

        try {
            if (Bukkit.getPluginManager().isPluginEnabled("floodgate")) {
                BedrockFormTransport client = findFloodgate(playerId, failure -> onFailure.accept("floodgate", failure));
                if (client != null) {
                    return new Lookup(client, false);
                }
            }
        } catch (RuntimeException | LinkageError e) {
            onFailure.accept("floodgate", e);
            failed = true;
        }

        return new Lookup(null, failed);
    }

    private static BedrockFormTransport findGeyser(UUID playerId, Consumer<Throwable> onFailure) {
        GeyserApi geyser = GeyserApi.api();
        if (geyser == null) {
            throw new IllegalStateException("Geyser's API is unavailable");
        }
        GeyserConnection connection = geyser.connectionByUuid(playerId);
        return connection == null ? null : new BedrockFormTransport(Connection.class, connection, null,
                () -> connection.closeForm(), onFailure);
    }

    private static BedrockFormTransport findFloodgate(UUID playerId, Consumer<Throwable> onFailure) {
        FloodgateApi floodgate = FloodgateApi.getInstance();
        if (floodgate == null) {
            throw new IllegalStateException("Floodgate's API is unavailable");
        }
        return !floodgate.isFloodgatePlayer(playerId) ? null : new BedrockFormTransport(FloodgateApi.class, floodgate,
                playerId, () -> floodgate.closeForm(playerId), onFailure);
    }

    Delivery sendChoices(String title, String content, List<Button> buttons, IntConsumer onSelect, Runnable onClose) {
        return deliver(forms -> {
            Object builder = forms.simple().invoke(null);
            forms.content().invoke(builder, content);
            for (Button button : buttons) {
                if (button.imagePath() == null) {
                    forms.button().invoke(builder, button.text());
                } else {
                    forms.imageButton().invoke(builder, button.text(), forms.pathImageType(), button.imagePath());
                }
            }
            return send(forms, builder, title, forms.clickedButtonId(), value -> onSelect.accept((int) value), onClose);
        });
    }

    Delivery sendRename(String title, String label, String currentName, Consumer<String> onSubmit, Runnable onClose) {
        return deliver(forms -> {
            Object builder = forms.custom().invoke(null);
            forms.input().invoke(builder, label, "", currentName);
            return send(forms, builder, title, forms.asInput(), value -> onSubmit.accept((String) value), onClose, 0);
        });
    }

    private Delivery deliver(FormSender sender) {
        try {
            // Bind the form builders in the receiving provider's classloader.
            return sender.send(FORM_APIS.get(apiType)) ? Delivery.SENT : Delivery.FAILED;
        } catch (ReflectiveOperationException | LinkageError | RuntimeException e) {
            onFailure.accept(e);
            return Delivery.FAILED;
        }
    }

    void closeForm() {
        try {
            close.run();
        } catch (LinkageError | RuntimeException e) {
            onFailure.accept(e);
        }
    }

    private boolean send(FormApi forms, Object builder, String title, Method readResult,
            Consumer<Object> onResult, Runnable onClose, Object... resultArgs) throws ReflectiveOperationException {
        Consumer<Object> handler = response -> {
            Object value;
            try {
                value = readResult.invoke(response, resultArgs);
            } catch (ReflectiveOperationException e) {
                onClose.run();
                return;
            }
            onResult.accept(value);
        };
        forms.title().invoke(builder, title);
        forms.validResultHandler().invoke(builder, handler);
        forms.closedOrInvalidResultHandler().invoke(builder, onClose);
        Object form = forms.build().invoke(builder);
        Method sendForm = forms.sendForm();
        return (boolean) (target == null ? sendForm.invoke(api, form) : sendForm.invoke(api, target, form));
    }

    record Button(String text, String imagePath, Runnable action) {
        static Button choice(String text, String imagePath, Runnable action) {
            // Let Bedrock apply its own text color for each button state.
            return new Button(ChatColor.stripColor(text), imagePath, action);
        }
    }

    record Lookup(BedrockFormTransport client, boolean failed) {
        Delivery unavailableDelivery() {
            return failed ? Delivery.FAILED : Delivery.UNSUPPORTED;
        }
    }

    @FunctionalInterface
    private interface FormSender {
        boolean send(FormApi forms) throws ReflectiveOperationException;
    }

    private record FormApi(Method sendForm, Method title, Method validResultHandler,
                           Method closedOrInvalidResultHandler, Method build,
                           Method simple, Method content, Method button, Method imageButton, Object pathImageType,
                           Method clickedButtonId,
                           Method custom, Method input, Method asInput) {
    }
}

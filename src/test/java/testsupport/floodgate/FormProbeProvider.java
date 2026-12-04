package testsupport.floodgate;

import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.bukkit.plugin.java.JavaPlugin;
import org.geysermc.cumulus.form.Form;
import org.geysermc.cumulus.form.impl.FormDefinitions;
import org.geysermc.floodgate.api.FloodgateApi;
import org.geysermc.floodgate.api.InstanceHolder;

/** Captures real Cumulus forms while leaving network transport out of the headless Paper probe. */
public final class FormProbeProvider extends JavaPlugin {
    private final Set<UUID> bedrockPlayers = new HashSet<>();
    private final Map<UUID, Form> forms = new HashMap<>();
    private final Set<UUID> failedLookups = new HashSet<>();
    private final Map<UUID, SendFailure> nextSendFailures = new HashMap<>();
    private final Map<UUID, Form> failedForms = new HashMap<>();

    @Override
    public void onEnable() {
        FloodgateApi api = (FloodgateApi) Proxy.newProxyInstance(getClassLoader(),
                new Class<?>[] {FloodgateApi.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "isFloodgatePlayer" -> isBedrockPlayer((UUID) args[0]);
                    case "sendForm" -> sendForm((UUID) args[0], (Form) args[1]);
                    case "closeForm" -> forms.remove((UUID) args[0]) != null;
                    default -> throw new UnsupportedOperationException(method.toString());
                });
        InstanceHolder.set(api, null, null, null, null, null, UUID.randomUUID());
    }

    public void connect(UUID playerId) {
        bedrockPlayers.add(playerId);
    }

    public Form currentForm(UUID playerId) {
        return forms.get(playerId);
    }

    public void failLookup(UUID playerId) {
        failedLookups.add(playerId);
    }

    public void failNextSend(UUID playerId, SendFailure failure) {
        nextSendFailures.put(playerId, failure);
    }

    public Form takeFailedForm(UUID playerId) {
        return failedForms.remove(playerId);
    }

    private boolean isBedrockPlayer(UUID playerId) {
        if (failedLookups.remove(playerId)) {
            throw new NoClassDefFoundError("Simulated Bedrock provider lookup failure");
        }
        return bedrockPlayers.contains(playerId);
    }

    private boolean sendForm(UUID playerId, Form form) {
        forms.put(playerId, form);
        SendFailure failure = nextSendFailures.remove(playerId);
        if (failure == null) {
            return true;
        }
        // A provider may retain the form or queue a client response before reporting failure.
        failedForms.put(playerId, form);
        if (failure == SendFailure.THROW) {
            throw new IllegalStateException("Simulated Bedrock form send failure");
        }
        return false;
    }

    public void respond(UUID playerId, Form form, String response) throws Exception {
        forms.remove(playerId, form);
        FormDefinitions.instance().definitionFor(form).handleFormResponse(form, response);
    }

    public enum SendFailure {
        REJECT, THROW
    }
}

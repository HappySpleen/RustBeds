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

    @Override
    public void onEnable() {
        FloodgateApi api = (FloodgateApi) Proxy.newProxyInstance(getClassLoader(),
                new Class<?>[] {FloodgateApi.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "isFloodgatePlayer" -> bedrockPlayers.contains((UUID) args[0]);
                    case "sendForm" -> {
                        forms.put((UUID) args[0], (Form) args[1]);
                        yield true;
                    }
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

    public void respond(UUID playerId, Form form, String response) throws Exception {
        forms.remove(playerId, form);
        FormDefinitions.instance().definitionFor(form).handleFormResponse(form, response);
    }
}

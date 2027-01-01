package dev.quantum.cutscene;

import dev.quantum.cutscene.net.Net;
import net.minecraftforge.fml.common.Mod;

@Mod(QuantumCutscene.MODID)
public class QuantumCutscene {
    public static final String MODID = "quantumcutscene";

    public QuantumCutscene() {
        Net.register();
    }
}

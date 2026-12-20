package com.pickupnotifier;

import net.minecraftforge.fml.common.Mod;

@Mod(PickupNotifier.MODID)
public class PickupNotifier {
    public static final String MODID = "pickupnotifier";

    public PickupNotifier() {
        // Мод клиентский: вся логика регистрируется через @Mod.EventBusSubscriber
        // в классе PickupHandler (только на стороне клиента), поэтому здесь пусто.
    }
}

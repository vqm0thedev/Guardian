package dev.guardian.raycastor.paper.net;

import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.*;

import java.lang.reflect.Field;

/** Which entity a clientbound packet is about (-1 = none / not entity-specific). */
final class EntityPackets {
    private static final Field MOVE_ID = field(ClientboundMoveEntityPacket.class, "entityId");
    private static final Field HEAD_ID = field(ClientboundRotateHeadPacket.class, "entityId");
    private static final Field EVENT_ID = field(ClientboundEntityEventPacket.class, "entityId");

    private EntityPackets() {}

    private static Field field(Class<?> c, String name) {
        try {
            Field f = c.getDeclaredField(name);
            f.setAccessible(true);
            return f;
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private static int read(Field f, Object o) {
        try {
            return f.getInt(o);
        } catch (IllegalAccessException e) {
            return -1;
        }
    }

    static int entityId(Packet<?> p) {
        if (p instanceof ClientboundAddEntityPacket x) return x.getId();
        if (p instanceof ClientboundSetEntityDataPacket x) return x.id();
        if (p instanceof ClientboundSetEquipmentPacket x) return x.getEntity();
        if (p instanceof ClientboundMoveEntityPacket x) return read(MOVE_ID, x);
        if (p instanceof ClientboundRotateHeadPacket x) return read(HEAD_ID, x);
        if (p instanceof ClientboundTeleportEntityPacket x) return x.id();
        if (p instanceof ClientboundEntityPositionSyncPacket x) return x.id();
        if (p instanceof ClientboundSetEntityMotionPacket x) return x.getId();
        if (p instanceof ClientboundUpdateAttributesPacket x) return x.getEntityId();
        if (p instanceof ClientboundEntityEventPacket x) return read(EVENT_ID, x);
        if (p instanceof ClientboundAnimatePacket x) return x.getId();
        if (p instanceof ClientboundHurtAnimationPacket x) return x.id();
        if (p instanceof ClientboundDamageEventPacket x) return x.entityId();
        if (p instanceof ClientboundSoundEntityPacket x) return x.getId();
        if (p instanceof ClientboundUpdateMobEffectPacket x) return x.getEntityId();
        if (p instanceof ClientboundRemoveMobEffectPacket x) return x.entityId();
        if (p instanceof ClientboundSetPassengersPacket x) return x.getVehicle();
        if (p instanceof ClientboundSetEntityLinkPacket x) return x.getSourceId();
        if (p instanceof ClientboundTakeItemEntityPacket x) return x.getItemId();
        if (p instanceof ClientboundProjectilePowerPacket x) return x.getId();
        if (p instanceof ClientboundMoveMinecartPacket x) return x.entityId();
        return -1;
    }
}

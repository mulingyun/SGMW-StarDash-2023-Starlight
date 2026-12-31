package android.car;

import android.content.Context;
import android.content.ServiceConnection;

/** Compile-only stub; the real class is on the head unit's boot classpath (/system/framework/android.car.jar).
 *  The 2023 head unit runs the Android 9 car API: createCar(Context, ServiceConnection) + connect(). */
public final class Car {
    public static final String PROPERTY_SERVICE = "property";

    /** Android 9 (SDK 28) signature used by the 2023 Wuling Starlight. */
    public static Car createCar(Context context, ServiceConnection connection) {
        throw new RuntimeException("Stub!");
    }

    public void connect() {
        throw new RuntimeException("Stub!");
    }

    public Object getCarManager(String serviceName) {
        throw new RuntimeException("Stub!");
    }

    public void disconnect() {
        throw new RuntimeException("Stub!");
    }
}

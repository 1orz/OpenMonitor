package com.android.internal.telephony;

import android.os.Binder;
import android.os.IBinder;
import android.os.IInterface;

/**
 * Compile-time stub for IPhoneSubInfo. Real impl provided by the framework
 * at runtime; see {@link ITelephony} for the same compileOnly pattern.
 */
public interface IPhoneSubInfo extends IInterface {

    abstract class Stub extends Binder implements IPhoneSubInfo {

        public static IPhoneSubInfo asInterface(IBinder obj) {
            throw new RuntimeException("STUB");
        }
    }
}

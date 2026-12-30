package android.net.wifi;

import android.os.Binder;
import android.os.IBinder;
import android.os.IInterface;
import android.os.RemoteException;

public interface IWifiManager extends IInterface {
    boolean setWifiConnectedNetworkScorer(IBinder binder, IWifiConnectedNetworkScorer scorer) throws RemoteException;
    void clearWifiConnectedNetworkScorer() throws RemoteException;

    abstract class Stub extends Binder implements IWifiManager {
        public static IWifiManager asInterface(IBinder binder) { throw new RuntimeException("stub"); }
        @Override public IBinder asBinder() { throw new RuntimeException("stub"); }
    }
}

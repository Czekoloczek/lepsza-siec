package android.net.wifi;

import android.os.Binder;
import android.os.IBinder;
import android.os.IInterface;
import android.os.RemoteException;

public interface IWifiConnectedNetworkScorer extends IInterface {
    void onStart(WifiConnectedSessionInfo sessionInfo) throws RemoteException;
    void onStop(int sessionId) throws RemoteException;
    void onSetScoreUpdateObserver(IScoreUpdateObserver observer) throws RemoteException;
    void onNetworkSwitchAccepted(int sessionId, int targetNetworkId, String targetBssid) throws RemoteException;
    void onNetworkSwitchRejected(int sessionId, int targetNetworkId, String targetBssid) throws RemoteException;
    void onL3DataStallSuspected(int sessionId) throws RemoteException;

    abstract class Stub extends Binder implements IWifiConnectedNetworkScorer {
        @Override public IBinder asBinder() { throw new RuntimeException("stub"); }
    }
}

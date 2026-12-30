package android.net.wifi;

import android.os.IInterface;
import android.os.RemoteException;

public interface IScoreUpdateObserver extends IInterface {
    void notifyStatusUpdate(int sessionId, boolean isUsable) throws RemoteException;
}

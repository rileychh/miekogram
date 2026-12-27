package org.telegram.messenger.voip;

import android.annotation.TargetApi;
import android.os.Build;
import android.telecom.Connection;
import android.telecom.ConnectionRequest;
import android.telecom.ConnectionService;
import android.telecom.PhoneAccountHandle;

import org.telegram.messenger.FileLog;

/**
 * Created by grishka on 09.01.2018.
 */

@TargetApi(Build.VERSION_CODES.O)
public class TelegramConnectionService extends ConnectionService {

	@Override
	public Connection onCreateIncomingConnection(PhoneAccountHandle connectionManagerPhoneAccount, ConnectionRequest request) {
		FileLog.d("onCreateIncomingConnection");
		return SystemCall.createConnection(request);
	}

	@Override
	public void onCreateIncomingConnectionFailed(PhoneAccountHandle connectionManagerPhoneAccount, ConnectionRequest request) {
		FileLog.e("onCreateIncomingConnectionFailed");
		SystemCall.onCreateConnectionFailed(request);
	}

	@Override
	public Connection onCreateOutgoingConnection(PhoneAccountHandle connectionManagerPhoneAccount, ConnectionRequest request) {
		FileLog.d("onCreateOutgoingConnection");
		return SystemCall.createConnection(request);
	}

	@Override
	public void onCreateOutgoingConnectionFailed(PhoneAccountHandle connectionManagerPhoneAccount, ConnectionRequest request) {
		FileLog.e("onCreateOutgoingConnectionFailed");
		SystemCall.onCreateConnectionFailed(request);
	}
}

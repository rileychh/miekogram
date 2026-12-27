package org.telegram.messenger.voip;

import android.content.ComponentName;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.drawable.Icon;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Looper;
import android.telecom.CallAudioState;
import android.telecom.Connection;
import android.telecom.ConnectionRequest;
import android.telecom.DisconnectCause;
import android.telecom.PhoneAccount;
import android.telecom.PhoneAccountHandle;
import android.telecom.TelecomManager;
import android.text.TextUtils;

import androidx.annotation.RequiresApi;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.ContactsController;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.R;
import org.telegram.tgnet.TLRPC;

import dev.rileychh.nekogram.NekoConfig;

/**
 * A private call registered with Android's Telecom framework as a self-managed call, which is what watches, cars and
 * Bluetooth devices read. It outlives {@link VoIPService} on purpose: since Android 13 an incoming call rings from
 * {@link VoIPPreNotificationService} and the service only starts once the call is answered.
 *
 * Registration is best effort. Until {@link #wasConnected()} the call must work without it, see
 * {@link VoIPService#configureDeviceForCall()}. Used on the main thread, except {@link #end} and {@link #setActive}.
 */
public final class SystemCall {

	private static final String ACCOUNT_ID = "private_calls";
	private static final String EXTRA_TOKEN = "system_call_token";

	private static SystemCall current;
	private static long lastToken;

	private final long token = ++lastToken;
	private final long callId;
	private final boolean outgoing;
	private final String name;
	private final Uri address;

	private volatile CallConnection connection;
	private volatile boolean wasConnected;
	private boolean active;
	private boolean ended;

	private SystemCall(TLRPC.User user, long callId, boolean outgoing) {
		this.callId = callId;
		this.outgoing = outgoing;
		this.name = ContactsController.formatName(user);
		// a real number lets the other device match its own contacts; without one it has only the name to show
		this.address = TextUtils.isEmpty(user.phone)
				? Uri.fromParts(PhoneAccount.SCHEME_SIP, "telegram", null)
				: Uri.fromParts(PhoneAccount.SCHEME_TEL, "+" + user.phone, null);
	}

	public static boolean isSupported() {
		if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
			return false;
		}
		final PackageManager pm = ApplicationLoader.applicationContext.getPackageManager();
		return pm.hasSystemFeature("android.software.telecom") || pm.hasSystemFeature("android.software.connectionservice");
	}

	/** Registers a ringing call; returns the existing registration when this call already has one. */
	static SystemCall registerIncoming(TLRPC.User user, long callId) {
		final SystemCall existing = getIncoming(callId);
		if (existing != null) {
			return existing;
		}
		return register(user, callId, false);
	}

	static SystemCall registerOutgoing(TLRPC.User user) {
		return register(user, 0, true);
	}

	static SystemCall getIncoming(long callId) {
		return current != null && !current.outgoing && current.callId == callId ? current : null;
	}

	private static SystemCall register(TLRPC.User user, long callId, boolean outgoing) {
		if (user == null || !NekoConfig.systemCalls || !isSupported()) {
			return null;
		}
		if (current != null) {
			current.end(new DisconnectCause(DisconnectCause.CANCELED));
		}
		final SystemCall call = new SystemCall(user, callId, outgoing);
		try {
			final TelecomManager tm = (TelecomManager) ApplicationLoader.applicationContext.getSystemService(Context.TELECOM_SERVICE);
			final PhoneAccountHandle handle = registerAccount(tm);
			if (outgoing ? !tm.isOutgoingCallPermitted(handle) : !tm.isIncomingCallPermitted(handle)) {
				FileLog.d("SystemCall: not permitted by the system now");
				return null;
			}
			current = call;
			final Bundle callExtras = new Bundle();
			callExtras.putLong(EXTRA_TOKEN, call.token);
			if (outgoing) {
				final Bundle extras = new Bundle();
				extras.putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, handle);
				extras.putBundle(TelecomManager.EXTRA_OUTGOING_CALL_EXTRAS, callExtras);
				tm.placeCall(call.address, extras);
			} else {
				callExtras.putParcelable(TelecomManager.EXTRA_INCOMING_CALL_ADDRESS, call.address);
				tm.addNewIncomingCall(handle, callExtras);
			}
			return call;
		} catch (Throwable e) {
			FileLog.e(e);
			call.end(new DisconnectCause(DisconnectCause.ERROR));
			return null;
		}
	}

	@RequiresApi(Build.VERSION_CODES.O)
	private static PhoneAccountHandle registerAccount(TelecomManager tm) {
		final Context context = ApplicationLoader.applicationContext;
		final PhoneAccountHandle handle = getAccountHandle();
		tm.registerPhoneAccount(new PhoneAccount.Builder(handle, context.getApplicationInfo().loadLabel(context.getPackageManager()))
				.setCapabilities(PhoneAccount.CAPABILITY_SELF_MANAGED)
				.setIcon(Icon.createWithResource(context, R.mipmap.ic_launcher))
				.setHighlightColor(0xff2ca5e0)
				.addSupportedUriScheme(PhoneAccount.SCHEME_TEL)
				.addSupportedUriScheme(PhoneAccount.SCHEME_SIP)
				.build());
		return handle;
	}

	@RequiresApi(Build.VERSION_CODES.M)
	private static PhoneAccountHandle getAccountHandle() {
		return new PhoneAccountHandle(new ComponentName(ApplicationLoader.applicationContext, TelegramConnectionService.class), ACCOUNT_ID);
	}

	public static void unregisterAccount() {
		if (!isSupported() || current != null) {
			// unregistering would drop the call in progress
			return;
		}
		try {
			((TelecomManager) ApplicationLoader.applicationContext.getSystemService(Context.TELECOM_SERVICE)).unregisterPhoneAccount(getAccountHandle());
		} catch (Throwable e) {
			FileLog.e(e);
		}
	}

	private static SystemCall find(ConnectionRequest request) {
		final Bundle extras = request == null ? null : request.getExtras();
		return current != null && extras != null && extras.getLong(EXTRA_TOKEN) == current.token ? current : null;
	}

	@RequiresApi(Build.VERSION_CODES.O)
	static Connection createConnection(ConnectionRequest request) {
		final SystemCall call = find(request);
		if (call == null || call.wasConnected) {
			FileLog.d("SystemCall: the call is gone, canceling its connection");
			return Connection.createCanceledConnection();
		}
		final CallConnection connection = call.new CallConnection();
		if (!call.outgoing) {
			connection.setRinging();
		}
		call.connection = connection;
		call.wasConnected = true;
		// Telecom takes state changes only after it has received the connection returned here
		AndroidUtilities.runOnUIThread(() -> {
			if (call.connection != connection) {
				return;
			}
			if (call.active) {
				connection.setActive();
			} else if (call.outgoing) {
				connection.setDialing();
			}
		});
		return connection;
	}

	static void onCreateConnectionFailed(ConnectionRequest request) {
		final SystemCall call = find(request);
		if (call != null) {
			call.end(new DisconnectCause(DisconnectCause.ERROR));
		}
	}

	/** True once Telecom has taken the call, and stays true after it ends: from then on Telecom owns the audio. */
	boolean wasConnected() {
		return wasConnected;
	}

	CallAudioState getAudioState() {
		final CallConnection connection = this.connection;
		return connection == null ? null : connection.getCallAudioState();
	}

	void setAudioRoute(int route) {
		final CallConnection connection = this.connection;
		if (connection != null) {
			connection.setAudioRoute(route);
		}
	}

	void setActive() {
		if (Looper.myLooper() != Looper.getMainLooper()) {
			AndroidUtilities.runOnUIThread(this::setActive);
			return;
		}
		active = true;
		if (connection != null && connection.getState() != Connection.STATE_ACTIVE) {
			connection.setActive();
		}
	}

	void end(DisconnectCause cause) {
		if (Looper.myLooper() != Looper.getMainLooper()) {
			AndroidUtilities.runOnUIThread(() -> end(cause));
			return;
		}
		if (ended) {
			return;
		}
		ended = true;
		if (current == this) {
			current = null;
		}
		if (connection != null) {
			connection.setDisconnected(cause);
			connection.destroy();
			connection = null;
		}
	}

	private VoIPService getService() {
		final VoIPService service = VoIPService.getSharedInstance();
		return service != null && service.ownsSystemCall(this) ? service : null;
	}

	private void onAnsweredFromSystem() {
		final VoIPService service = getService();
		if (service != null) {
			service.acceptIncomingCallFromSystem();
			return;
		}
		VoIPPreNotificationService.answerFromSystem(ApplicationLoader.applicationContext, callId);
	}

	private void onEndedFromSystem(int cause) {
		final VoIPService service = getService();
		end(new DisconnectCause(cause));
		if (service != null) {
			service.hangUp();
		} else if (VoIPPreNotificationService.isPending(callId)) {
			VoIPPreNotificationService.decline(ApplicationLoader.applicationContext, VoIPService.DISCARD_REASON_HANGUP);
		}
	}

	@RequiresApi(Build.VERSION_CODES.O)
	private final class CallConnection extends Connection {

		CallConnection() {
			setConnectionProperties(PROPERTY_SELF_MANAGED);
			setConnectionCapabilities(CAPABILITY_MUTE);
			setAudioModeIsVoip(true);
			setAddress(address, TelecomManager.PRESENTATION_ALLOWED);
			setCallerDisplayName(name, TelecomManager.PRESENTATION_ALLOWED);
		}

		@Override
		public void onCallAudioStateChanged(CallAudioState state) {
			FileLog.d("SystemCall: audio state " + state);
			final VoIPService service = getService();
			if (service != null) {
				service.onSystemAudioStateChanged(state);
			}
		}

		@Override
		public void onShowIncomingCallUi() {
			// the call is already ringing: the app does not wait for Telecom to show it
		}

		@Override
		public void onStateChanged(int state) {
			FileLog.d("SystemCall: state " + stateToString(state));
		}

		@Override
		public void onAnswer() {
			onAnsweredFromSystem();
		}

		@Override
		public void onReject() {
			onEndedFromSystem(DisconnectCause.REJECTED);
		}

		@Override
		public void onReject(int rejectReason) {
			onReject();
		}

		@Override
		public void onReject(String replyMessage) {
			onReject();
		}

		@Override
		public void onDisconnect() {
			onEndedFromSystem(DisconnectCause.LOCAL);
		}

		@Override
		public void onAbort() {
			onDisconnect();
		}

		@Override
		public void onSilence() {
			final VoIPService service = getService();
			if (service != null) {
				service.stopRinging();
			} else {
				VoIPPreNotificationService.stopRinging();
			}
		}
	}
}

/* SPDX-License-Identifier: Apache-2.0
 *
 * Copyright © 2017-2021 Jason A. Donenfeld <Jason@zx2c4.com>. All Rights Reserved.
 */

#include <jni.h>
#include <stdlib.h>
#include <string.h>

struct go_string { const char *str; long n; };
extern int awgTurnOn(struct go_string ifname, int tun_fd, struct go_string settings);
extern void awgTurnOff(int handle);
extern int awgGetSocketV4(int handle);
extern int awgGetSocketV6(int handle);
extern char *awgGetConfig(int handle);
extern char *awgVersion();
extern void awgSetBlockedUids(int *uids, int n);
extern char *awgSetSiteRouting(struct go_string conf);

/* SZ Tunnel: lets the Go side ask Java which app owns a connection (see appblock.go). */
static JavaVM *g_vm;
static jclass g_backend;
static jmethodID g_owner_uid;
static jmethodID g_protect;

JNIEXPORT jint JNI_OnLoad(JavaVM *vm, void *reserved)
{
	JNIEnv *env;
	g_vm = vm;
	if ((*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_6) != JNI_OK)
		return JNI_ERR;
	jclass c = (*env)->FindClass(env, "org/amnezia/awg/GoBackend");
	if (c) {
		g_backend = (*env)->NewGlobalRef(env, c);
		g_owner_uid = (*env)->GetStaticMethodID(env, g_backend, "ownerUid", "(I[BI[BI)I");
		g_protect = (*env)->GetStaticMethodID(env, g_backend, "protectSocket", "(I)Z");
	}
	if ((*env)->ExceptionCheck(env))
		(*env)->ExceptionClear(env);
	return JNI_VERSION_1_6;
}

int awgOwnerUid(int proto, const unsigned char *src, int src_len, int sport, const unsigned char *dst, int dst_len, int dport)
{
	JNIEnv *env;
	int attached = 0;
	jint uid = -1;
	if (!g_vm || !g_backend || !g_owner_uid)
		return -1;
	jint st = (*g_vm)->GetEnv(g_vm, (void **)&env, JNI_VERSION_1_6);
	if (st == JNI_EDETACHED) {
		if ((*g_vm)->AttachCurrentThread(g_vm, &env, NULL) != JNI_OK)
			return -1;
		attached = 1;
	} else if (st != JNI_OK) {
		return -1;
	}
	jbyteArray s = (*env)->NewByteArray(env, src_len);
	jbyteArray d = (*env)->NewByteArray(env, dst_len);
	if (s && d) {
		(*env)->SetByteArrayRegion(env, s, 0, src_len, (const jbyte *)src);
		(*env)->SetByteArrayRegion(env, d, 0, dst_len, (const jbyte *)dst);
		uid = (*env)->CallStaticIntMethod(env, g_backend, g_owner_uid, proto, s, sport, d, dport);
		if ((*env)->ExceptionCheck(env)) {
			(*env)->ExceptionClear(env);
			uid = -1;
		}
	}
	if (s)
		(*env)->DeleteLocalRef(env, s);
	if (d)
		(*env)->DeleteLocalRef(env, d);
	if (attached)
		(*g_vm)->DetachCurrentThread(g_vm);
	return uid;
}

/* SZ Tunnel: keeps a socket of the site relay outside the tunnel (VpnService.protect, see sites.go). */
int awgProtect(int fd)
{
	JNIEnv *env;
	int attached = 0;
	jboolean ok = JNI_FALSE;
	if (!g_vm || !g_backend || !g_protect)
		return 0;
	jint st = (*g_vm)->GetEnv(g_vm, (void **)&env, JNI_VERSION_1_6);
	if (st == JNI_EDETACHED) {
		if ((*g_vm)->AttachCurrentThread(g_vm, &env, NULL) != JNI_OK)
			return 0;
		attached = 1;
	} else if (st != JNI_OK) {
		return 0;
	}
	ok = (*env)->CallStaticBooleanMethod(env, g_backend, g_protect, fd);
	if ((*env)->ExceptionCheck(env)) {
		(*env)->ExceptionClear(env);
		ok = JNI_FALSE;
	}
	if (attached)
		(*g_vm)->DetachCurrentThread(g_vm);
	return ok ? 1 : 0;
}

JNIEXPORT jstring JNICALL Java_org_amnezia_awg_GoBackend_awgSetSiteRouting(JNIEnv *env, jclass c, jstring conf)
{
	const char *conf_str = conf ? (*env)->GetStringUTFChars(env, conf, 0) : "";
	size_t conf_len = conf ? (*env)->GetStringUTFLength(env, conf) : 0;
	char *err = awgSetSiteRouting((struct go_string){ .str = conf_str, .n = conf_len });
	if (conf)
		(*env)->ReleaseStringUTFChars(env, conf, conf_str);
	if (!err)
		return NULL;
	jstring ret = (*env)->NewStringUTF(env, err);
	free(err);
	return ret;
}

JNIEXPORT void JNICALL Java_org_amnezia_awg_GoBackend_awgSetBlockedUids(JNIEnv *env, jclass c, jintArray uids)
{
	jsize n = uids ? (*env)->GetArrayLength(env, uids) : 0;
	jint *p = n ? (*env)->GetIntArrayElements(env, uids, NULL) : NULL;
	awgSetBlockedUids((int *)p, n);
	if (p)
		(*env)->ReleaseIntArrayElements(env, uids, p, JNI_ABORT);
}

JNIEXPORT jint JNICALL Java_org_amnezia_awg_GoBackend_awgTurnOn(JNIEnv *env, jclass c, jstring ifname, jint tun_fd, jstring settings)
{
	const char *ifname_str = (*env)->GetStringUTFChars(env, ifname, 0);
	size_t ifname_len = (*env)->GetStringUTFLength(env, ifname);
	const char *settings_str = (*env)->GetStringUTFChars(env, settings, 0);
	size_t settings_len = (*env)->GetStringUTFLength(env, settings);
	int ret = awgTurnOn((struct go_string){
		.str = ifname_str,
		.n = ifname_len
	}, tun_fd, (struct go_string){
		.str = settings_str,
		.n = settings_len
	});
	(*env)->ReleaseStringUTFChars(env, ifname, ifname_str);
	(*env)->ReleaseStringUTFChars(env, settings, settings_str);
	return ret;
}

JNIEXPORT void JNICALL Java_org_amnezia_awg_GoBackend_awgTurnOff(JNIEnv *env, jclass c, jint handle)
{
	awgTurnOff(handle);
}

JNIEXPORT jint JNICALL Java_org_amnezia_awg_GoBackend_awgGetSocketV4(JNIEnv *env, jclass c, jint handle)
{
	return awgGetSocketV4(handle);
}

JNIEXPORT jint JNICALL Java_org_amnezia_awg_GoBackend_awgGetSocketV6(JNIEnv *env, jclass c, jint handle)
{
	return awgGetSocketV6(handle);
}

JNIEXPORT jstring JNICALL Java_org_amnezia_awg_GoBackend_awgGetConfig(JNIEnv *env, jclass c, jint handle)
{
	jstring ret;
	char *config = awgGetConfig(handle);
	if (!config)
		return NULL;
	ret = (*env)->NewStringUTF(env, config);
	free(config);
	return ret;
}

JNIEXPORT jstring JNICALL Java_org_amnezia_awg_GoBackend_awgVersion(JNIEnv *env, jclass c)
{
	jstring ret;
	char *version = awgVersion();
	if (!version)
		return NULL;
	ret = (*env)->NewStringUTF(env, version);
	free(version);
	return ret;
}

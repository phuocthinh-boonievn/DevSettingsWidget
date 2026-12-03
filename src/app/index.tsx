import { useLocalSearchParams } from 'expo-router';
import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { AppState, Platform, Pressable, ScrollView, StyleSheet, Text, View, useColorScheme } from 'react-native';
import { SafeAreaView } from 'react-native-safe-area-context';

import { getDeviceContext, openTarget, readLastRoute, type LastRouteRead } from '../platform/device';
import { selectOpeners } from '../platform/openers';
import type { AndroidIntentAttempt, DeviceContext, OpenTarget } from '../platform/types';

const isOpenTarget = (v: unknown): v is OpenTarget => v === 'developerOptions' || v === 'wirelessDebugging';

export default function Home() {
  const dark = useColorScheme() === 'dark';
  const c = dark ? palette.dark : palette.light;
  const params = useLocalSearchParams<{ open?: string }>();
  const [ctx, setCtx] = useState<DeviceContext>(() => getDeviceContext());
  const [message, setMessage] = useState<string | null>(null);
  const [lastRoute, setLastRoute] = useState<LastRouteRead>({ status: 'empty' });
  const autoFired = useRef(false);

  const refresh = useCallback(() => {
    setCtx(getDeviceContext());
    setLastRoute(readLastRoute());
    if (Platform.OS === 'android') {
      import('../widget/widget-task-handler')
        .then((m) => m.refreshWidgets())
        .catch(() => undefined);
    }
  }, []);

  useEffect(() => {
    const sub = AppState.addEventListener('change', (s) => s === 'active' && refresh());
    return () => sub.remove();
  }, [refresh]);

  const open = useCallback(async (target: OpenTarget) => {
    try {
      const res = await openTarget(target);
      setLastRoute(readLastRoute());
      if (!res.opened) {
        setMessage(res.hint ?? 'No route opened.');
        return;
      }
      const route = `${res.opened.label} (${res.opened.id})`;
      setMessage(res.hint ? `${route}. ${res.hint}` : route);
    } catch {
      setMessage('Could not run this route.');
    }
  }, []);

  // Deep link: devsettings://?open=developerOptions (used by the iOS widget / shortcuts).
  useEffect(() => {
    if (!autoFired.current && isOpenTarget(params.open)) {
      autoFired.current = true;
      void open(params.open);
    }
  }, [params.open, open]);

  const plan = useMemo(() => selectOpeners(ctx, 'developerOptions'), [ctx]);
  const canPinWidget = Platform.OS === 'android' && (ctx.apiLevel ?? 0) >= 26;
  const devOn = ctx.devOptionsEnabled === true;
  const devOff = ctx.devOptionsEnabled === false;
  const devState = ctx.devOptionsEnabled === null ? 'Unknown' : devOn ? 'On' : 'Off';
  const statusColor = devOn ? c.ok : devOff ? c.warn : c.sub;
  const firstIntent = plan.attempts.find((a): a is AndroidIntentAttempt => a.kind === 'androidIntent');
  const tapWill =
    Platform.OS === 'ios'
      ? 'A tap opens this app’s page in Settings.'
      : devOn
        ? 'A tap opens Developer options.'
        : devOff
          ? 'A tap tries Software information first, so you can tap Build number 7 times. If that page is missing, it opens About phone.'
          : 'A tap tries Developer options, then Software information.';
  const lastRouteText =
    lastRoute.status === 'ok'
      ? `${lastRoute.label} (${lastRoute.id})`
      : lastRoute.status === 'error'
        ? 'Could not read the last route.'
        : 'Not tried yet';

  return (
    <SafeAreaView style={[styles.root, { backgroundColor: c.bg }]}>
      <ScrollView contentContainerStyle={styles.content}>
        <Text style={[styles.kicker, { color: c.accent }]}>DevSettings</Text>
        <Text style={[styles.title, { color: c.fg }]}>Developer options</Text>
        <Text style={[styles.sub, { color: c.sub }]}>
          {ctx.manufacturer ?? 'Unknown device'} · {Platform.OS}
          {ctx.apiLevel ? ` · API ${ctx.apiLevel}` : ''}
        </Text>

        <View style={[styles.card, { backgroundColor: c.card }]}>
          <View style={styles.statusRow}>
            <View style={[styles.dot, { backgroundColor: statusColor }]} />
            <Text style={[styles.statusLabel, { color: c.fg }]}>Developer options {devState}</Text>
          </View>
          <Text style={[styles.body, { color: c.sub }]}>{tapWill}</Text>
          <Text style={[styles.meta, { color: c.sub }]}>Last route: {lastRouteText}</Text>
          {firstIntent ? (
            <Text style={[styles.meta, { color: c.sub }]}>First step: {firstIntent.label}</Text>
          ) : null}
        </View>

        <Pressable
          accessibilityRole="button"
          accessibilityLabel={Platform.OS === 'ios' ? 'Open Settings' : 'Test this route'}
          onPress={() => open('developerOptions')}
          style={({ pressed }) => [styles.bigButton, { backgroundColor: c.accent }, pressed && { opacity: 0.88 }]}
        >
          <Text style={styles.bigButtonText}>{Platform.OS === 'ios' ? 'Open Settings' : 'Test this route'}</Text>
        </Pressable>

        {message ? (
          <View style={[styles.card, { backgroundColor: c.card }]}>
            <Text style={[styles.hint, { color: c.fg }]}>{message}</Text>
          </View>
        ) : null}

        {Platform.OS === 'android' && (ctx.apiLevel ?? 0) >= 30 ? (
          <Pressable onPress={() => open('wirelessDebugging')} style={[styles.secondary, { borderColor: c.accent }]}>
            <Text style={[styles.secondaryText, { color: c.accent }]}>Wireless debugging (best effort)</Text>
          </Pressable>
        ) : null}

        {canPinWidget ? (
          <Pressable
            onPress={async () => {
              const { requestPinWidget } = await import('react-native-android-widget');
              const { WIDGET_NAME } = await import('../widget/DevSettingsWidget');
              const ok = await requestPinWidget({ widgetName: WIDGET_NAME }).catch(() => false);
              if (!ok) setMessage('Long-press the home screen → Widgets → DevSettings Widget.');
            }}
            style={[styles.secondary, { borderColor: c.accent }]}
          >
            <Text style={[styles.secondaryText, { color: c.accent }]}>Add widget to home screen</Text>
          </Pressable>
        ) : null}

        {Platform.OS === 'ios' ? (
          <Text style={[styles.note, { color: c.sub }]}>
            iOS has no public link to Developer Mode. This opens Settings; then go to Privacy & Security → Developer Mode.
          </Text>
        ) : null}

        <Text style={[styles.section, { color: c.sub }]}>Open chain on this device</Text>
        {plan.attempts.map((a, i) => (
          <Text key={a.id} style={[styles.attempt, { color: c.sub }]}>
            {i + 1}. {a.label}
            {a.bestEffort ? ' (best effort)' : ''}
          </Text>
        ))}
      </ScrollView>
    </SafeAreaView>
  );
}

const palette = {
  light: { bg: '#F4F6F8', fg: '#121417', sub: '#5C6670', card: '#FFFFFF', accent: '#1F6FEB', ok: '#1B7F4E', warn: '#B86E00' },
  dark: { bg: '#101214', fg: '#F3F5F7', sub: '#A3ACB5', card: '#1C1F23', accent: '#6BA3FF', ok: '#4CC38A', warn: '#E3A008' },
};

const styles = StyleSheet.create({
  root: { flex: 1 },
  content: { paddingHorizontal: 20, paddingTop: 12, paddingBottom: 32, gap: 14 },
  kicker: { fontSize: 13, fontWeight: '700', letterSpacing: 0.4 },
  title: { fontSize: 32, fontWeight: '700', letterSpacing: -0.4 },
  sub: { fontSize: 14, marginTop: -6 },
  bigButton: { borderRadius: 16, paddingVertical: 18, alignItems: 'center' },
  bigButtonText: { color: '#FFFFFF', fontSize: 17, fontWeight: '700' },
  card: { borderRadius: 16, padding: 16, gap: 8 },
  statusRow: { flexDirection: 'row', alignItems: 'center', gap: 8 },
  dot: { width: 8, height: 8, borderRadius: 4 },
  statusLabel: { fontSize: 16, fontWeight: '700' },
  body: { fontSize: 15, lineHeight: 21 },
  meta: { fontSize: 13, lineHeight: 18 },
  hint: { fontSize: 15, lineHeight: 21 },
  secondary: { borderWidth: 1.5, borderRadius: 14, paddingVertical: 14, alignItems: 'center' },
  secondaryText: { fontSize: 16, fontWeight: '600' },
  note: { fontSize: 13, lineHeight: 19 },
  section: { fontSize: 12, fontWeight: '700', marginTop: 8, letterSpacing: 0.6 },
  attempt: { fontSize: 14, lineHeight: 20 },
});

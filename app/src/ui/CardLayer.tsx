import { useEffect, useState } from 'react';
import { KeyboardAvoidingView, Pressable, ScrollView, StyleSheet, View } from 'react-native';
import { useSafeAreaInsets } from 'react-native-safe-area-context';

import { cards } from '../app/cards';
import { useStore } from '../core/store';
import { colors, Field, Icon, Like, Panel, Pill, Words } from './look';

/** Whatever question or menu is open, over everything else. */
export function CardLayer() {
  const { card, id, problem, busy, text } = useStore(cards);
  const [typed, setTyped] = useState<string[]>([]);
  const edges = useSafeAreaInsets();
  useEffect(() => { setTyped(card?.inputs?.map((one) => one.value ?? '') ?? []); }, [id]); // eslint-disable-line react-hooks/exhaustive-deps
  if (!card) return null;
  // (Passwords go as typed; everything else without the blanks around it.)
  const press = (choice: typeof card.choices[number]) => choice.press((card.inputs ?? []).map((one, at) => (one.secret ? typed[at] ?? '' : (typed[at] ?? '').trim())));

  return (
    <View style={StyleSheet.absoluteFill}>
      <Pressable accessibilityLabel="Close" style={[StyleSheet.absoluteFill, { backgroundColor: 'rgba(0, 0, 0, 0.45)' }]} onPress={() => { if (card.canDismiss !== false && !busy) cards.close(); }} />
      <KeyboardAvoidingView behavior="padding" pointerEvents="box-none" style={{ flex: 1, alignItems: 'center', justifyContent: card.tiles ? 'flex-end' : 'center', padding: card.tiles ? 10 : 16, paddingBottom: card.tiles ? edges.bottom + 10 : 16 }}>
        <Panel style={{ width: '100%', maxWidth: 440, maxHeight: '88%', opacity: busy ? 0.7 : 1 }}>
          <ScrollView keyboardShouldPersistTaps="handled" style={{ flexGrow: 0 }} contentContainerStyle={{ padding: 20, gap: 10 }}>
            {!!card.title && <Words size={20} bold>{card.title}</Words>}
            {!!text && <Words faint>{text}</Words>}
            {!!card.tiles && (
              <View style={{ flexDirection: 'row', flexWrap: 'wrap', gap: 8 }}>
                {card.tiles.map((tile) => (
                  <Pressable key={tile.id} testID={tile.id} accessibilityRole="button" accessibilityState={{ selected: !!tile.on }} accessibilityLabel={tile.label} disabled={busy} onPress={() => tile.press()}
                    style={({ pressed }) => ({ flexGrow: 1, flexBasis: card.tiles!.length % 3 ? '40%' : '30%', minHeight: 92, borderRadius: 20, padding: 6, backgroundColor: tile.on ? colors.blue : colors.glass, alignItems: 'center', justifyContent: 'center', gap: 8, opacity: pressed ? 0.7 : 1 })}>
                    <Icon name={tile.icon} size={30} /><Words size={14} style={{ textAlign: 'center' }}>{tile.label}</Words>
                  </Pressable>
                ))}
              </View>
            )}
            {card.inputs?.map((one, at) => (
              <Field key={`${id} ${at}`} testID={`input${at}`} placeholder={one.hint} value={typed[at] ?? ''} maxLength={one.longest ?? 200} secureTextEntry={one.secret}
                textContentType={one.secret ? 'none' : undefined} autoComplete="off" keyboardType={one.email ? 'email-address' : 'default'} editable={!busy}
                onChangeText={(now) => setTyped((all) => all.map((was, n) => (n === at ? now : was)))}
                onSubmitEditing={() => { const main = card.choices.find((choice) => choice.style === 'main'); if (main && at === card.inputs!.length - 1) press(main); }} />
            ))}
            {!!problem && <Words id="problem" style={{ color: colors.problem }}>{problem}</Words>}
            {card.choices.map((choice, at) => (
              <Pill key={`${id} ${at}`} id={`choice${at}`} label={choice.label} bold={choice.style === 'main'} disabled={busy} onPress={() => press(choice)}
                tint={choice.style === 'main' ? colors.go : choice.style === 'danger' ? colors.end : choice.chosen ? colors.blue : colors.glass}>
                {choice.more ? <><View style={{ flex: 1 }}><Words size={16}>{choice.label}</Words><Words faint size={13}>{choice.more}</Words></View><View style={{ transform: [{ scaleX: -1 }] }}><Icon name="back" size={18} color={colors.faint} /></View></>
                  : choice.like ? <><Like like={choice.like} size={26} /><Words style={{ marginLeft: 12 }}>{choice.label}</Words></> : undefined}
              </Pill>
            ))}
          </ScrollView>
        </Panel>
      </KeyboardAvoidingView>
    </View>
  );
}

/**
 * @format
 */

import React from 'react';
import { Linking, Text } from 'react-native';
import { SafeAreaProvider } from 'react-native-safe-area-context';
import ReactTestRenderer from 'react-test-renderer';
import App, { RELEASES_URL } from '../App';
import pkg from '../package.json';
import { ListItem } from '../src/ui/components';

test('renders correctly', async () => {
  await ReactTestRenderer.act(() => {
    ReactTestRenderer.create(<App />);
  });
});

test('displays installed version and opens GitHub releases download link', async () => {
  const openUrlSpy = jest.spyOn(Linking, 'openURL').mockResolvedValue(undefined);
  let renderer: ReactTestRenderer.ReactTestRenderer | undefined;

  try {
    await ReactTestRenderer.act(async () => {
      renderer = ReactTestRenderer.create(
        <SafeAreaProvider
          initialMetrics={{
            frame: { x: 0, y: 0, width: 390, height: 844 },
            insets: { top: 0, left: 0, right: 0, bottom: 0 },
          }}>
          <App />
        </SafeAreaProvider>,
      );
    });

    const texts = renderer!.root
      .findAllByType(Text)
      .map(node => node.props.children)
      .flat()
      .join(' ');
    expect(texts).toContain(`Installierte Version: v${pkg.version}`);
    expect(texts).toContain('github.com/QuixPos-com/AndroidPrinterAgent/releases');

    const releaseRow = renderer!.root
      .findAllByType(ListItem)
      .find(node => String(node.props.extra).includes('AndroidPrinterAgent/releases'));
    expect(releaseRow).toBeDefined();

    await ReactTestRenderer.act(async () => {
      await releaseRow!.props.onPress();
    });

    expect(openUrlSpy).toHaveBeenCalledWith(RELEASES_URL);
    expect(RELEASES_URL).toBe('https://github.com/QuixPos-com/AndroidPrinterAgent/releases');
  } finally {
    if (renderer) {
      await ReactTestRenderer.act(() => {
        renderer!.unmount();
      });
    }
    openUrlSpy.mockRestore();
  }
});

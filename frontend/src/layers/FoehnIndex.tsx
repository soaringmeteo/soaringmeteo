import { ColorScale, Color } from "../ColorScale";
import { colorScaleEl, Layer, ReactiveComponents, summarizerFromLocationDetails } from "./Layer";
import { ForecastMetadata } from "../data/ForecastMetadata";
import { useI18n, usingMessages } from "../i18n";
import { Zone } from "../data/Model";

// Colors must stay in sync with the backend `Raster.wrfRasters`
const foehnIndexColorScale = new ColorScale([
  [20,  new Color(0xff, 0xff, 0xff, 0)],
  [40,  new Color(0xfc, 0xae, 0x91, 1)],
  [60,  new Color(0xfb, 0x6a, 0x4a, 1)],
  [80,  new Color(0xde, 0x2d, 0x26, 1)],
  [100, new Color(0xa5, 0x0f, 0x15, 1)]
]);

export const foehnIndexLayer: Layer = {
  key: 'foehn-index',
  name: usingMessages(m => m.layerFoehnIndex()),
  title: usingMessages(m => m.layerFoehnIndexLegend()),
  dataPath: 'foehn-index',
  reactiveComponents(props: {
    forecastMetadata: ForecastMetadata,
    zone: Zone,
    hourOffset: number
  }): ReactiveComponents {

    const { m } = useI18n();

    const summarizer = summarizerFromLocationDetails(props, detailedForecast => {
      const foehnIndex = detailedForecast.foehnIndex;
      return [
        [
          () => m().summaryFoehnIndex(),
          foehnIndex === undefined ?
            <span>{ m().foehnIndexNoNearbyValley() }</span> :
            <b>{ foehnIndex }</b>
        ]
      ];
    });

    const mapKey = colorScaleEl(foehnIndexColorScale, value => `${value}`);

    const help = <>
      <p>{ m().helpLayerFoehnIndex1() }</p>
      <p>{ m().helpLayerFoehnIndex2() }</p>
    </>;

    return {
      summarizer,
      mapKey,
      help
    }
  }
};

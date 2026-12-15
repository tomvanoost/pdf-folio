// Copies the icons the app uses from Material Design Icons (@mdi/js, Apache 2.0) into renderer/js/icons.js
const mdi = require('@mdi/js');
const want = {
  folder: 'mdiFolderOutline', folderOpen: 'mdiFolderOpenOutline', folderPlus: 'mdiFolderPlusOutline', pdf: 'mdiFilePdfBox', filePlus: 'mdiFilePlusOutline',
  sort: 'mdiSortVariant', settings: 'mdiCogOutline', search: 'mdiMagnify', close: 'mdiClose', back: 'mdiArrowLeft', dots: 'mdiDotsVertical',
  edit: 'mdiPencilOutline', rename: 'mdiFormTextbox', move: 'mdiFolderMoveOutline', del: 'mdiTrashCanOutline', explorer: 'mdiFolderSearchOutline',
  sparkles: 'mdiCreation', image: 'mdiImageOutline', images: 'mdiImageMultipleOutline', office: 'mdiFileWordOutline', merge: 'mdiFileDocumentMultipleOutline',
  zoomIn: 'mdiMagnifyPlusOutline', zoomOut: 'mdiMagnifyMinusOutline', fitWidth: 'mdiArrowExpandHorizontal', fitPage: 'mdiFitToPageOutline',
  single: 'mdiFileOutline', double: 'mdiBookOpenPageVariantOutline', scroll: 'mdiViewDayOutline', bookmark: 'mdiBookmarkOutline', bookmarkOn: 'mdiBookmark',
  contents: 'mdiFormatListBulleted', pages: 'mdiViewGridOutline', speak: 'mdiAccountVoice', play: 'mdiPlay', pause: 'mdiPause', stop: 'mdiStop',
  prev: 'mdiSkipPrevious', next: 'mdiSkipNext', chevL: 'mdiChevronLeft', chevR: 'mdiChevronRight', chevD: 'mdiChevronDown', theme: 'mdiThemeLightDark',
  ocr: 'mdiTextRecognition', cursor: 'mdiCursorDefaultOutline', textEdit: 'mdiFormTextboxPassword', textBox: 'mdiFormatText', pen: 'mdiDraw',
  highlight: 'mdiMarker', underline: 'mdiFormatUnderline', strike: 'mdiFormatStrikethrough', eraser: 'mdiEraser', shapes: 'mdiShapeOutline',
  rect: 'mdiRectangleOutline', ellipse: 'mdiEllipseOutline', line: 'mdiVectorLine', arrow: 'mdiArrowTopRight', undo: 'mdiUndo', redo: 'mdiRedo',
  save: 'mdiContentSaveOutline', saveAs: 'mdiContentSaveEditOutline', copy: 'mdiContentCopy', paste: 'mdiContentPaste', duplicate: 'mdiContentDuplicate',
  front: 'mdiArrangeBringToFront', backward: 'mdiArrangeSendToBack', bold: 'mdiFormatBold', palette: 'mdiPaletteOutline', send: 'mdiSend',
  attach: 'mdiPaperclip', plus: 'mdiPlus', minus: 'mdiMinus', rotate: 'mdiRotateRight', pageAdd: 'mdiFilePlusOutline', pageDel: 'mdiFileRemoveOutline',
  up: 'mdiArrowUp', down: 'mdiArrowDown', insert: 'mdiFileImportOutline', check: 'mdiCheck', info: 'mdiInformationOutline', keyboard: 'mdiKeyboardOutline',
  voice: 'mdiTune', share: 'mdiShareVariantOutline', open: 'mdiOpenInNew', drag: 'mdiDragVertical', star: 'mdiStarOutline', book: 'mdiBookOpenVariant',
  grid: 'mdiViewGridOutline', list: 'mdiViewListOutline', refresh: 'mdiRefresh', print: 'mdiPrinterOutline', robot: 'mdiRobotOutline', pin: 'mdiPinOutline',
  signature: 'mdiSignatureFreehand', opacity: 'mdiOpacity', menu: 'mdiMenu', home: 'mdiHomeOutline', sidebar: 'mdiDockLeft', eye: 'mdiEyeOutline',
};
const out = {};
for (const [k, v] of Object.entries(want)) { if (!mdi[v]) throw new Error('missing ' + v); out[k] = mdi[v]; }
require('fs').writeFileSync(require('path').join(__dirname, '../renderer/js/icons.js'),
  '// Material Design Icons (Apache License 2.0), https://pictogrammers.com\nexport const ICONS = ' + JSON.stringify(out) + ';\n');
console.log(Object.keys(out).length, 'icons');

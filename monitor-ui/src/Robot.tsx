﻿import { useId } from 'react';

// 外觀只供辨識。角色 ID 不在內建清單時，仍有穩定的造型與專屬色。
const styles = [
  { color: '#f3ac34', d: '#b46c20', badge: 'PM', w: 33, angle: 12, hat: () => <>
      <path d="M-37 -94Q-35 -125 0 -125T37 -94Z" fill="currentColor"/>
      <rect x="-7" y="-128" width="14" height="33" rx="5" fill="#ffda73"/>
      <rect x="-43" y="-98" width="86" height="9" rx="4" fill="#ffc14b"/>
    </> },
  { color: '#45b8ab', d: '#217f78', badge: 'UI', w: 37, angle: 22, hat: () => <>
      <path d="M-34 -96Q-58 -119 -5 -119T33 -96Z" fill="currentColor"/>
      <path d="M-11 -119L-15 -126" strokeWidth="6"/>
      <path d="M-35 -96H34" strokeWidth="7"/>
    </> },
  { color: '#ee7846', d: '#ae452d', badge: 'API', w: 41, angle: 15, hat: (uid: string) => <>
      <rect x="-41" y="-114" width="82" height="24" rx="6" fill="currentColor"/>
      <rect x="-31" y="-109" width="62" height="10" fill={`url(#${uid}stripe)`}/>
      <path d="M-27 -114V-124H25V-114" fill="none" strokeWidth="6"/>
    </> },
  { color: '#8cabd8', d: '#4e6b98', badge: 'QA', w: 30, angle: 23, hat: () => <>
      <path d="M-30 -91Q-14 -125 18 -107L36 -92Z" fill="currentColor"/>
      <path d="M-19 -94L-36 -125M19 -94L36 -125" strokeWidth="3"/>
      <circle cx="-36" cy="-125" r="5" fill="#ee7442"/>
      <circle cx="36" cy="-125" r="5" fill="#ee7442"/>
    </> },
  { color: '#b397c9', d: '#775992', badge: 'CR', w: 34, angle: -10, hat: () => <>
      <path d="M-31 -93L-36 -117H36L31 -93Z" fill="#344b4b"/>
      <path d="M-32 -104H32V-95H-32Z" fill="#eac271"/>
      <path d="M-41 -94H41" strokeWidth="6"/>
      <circle cy="-105" r="7" fill="#ffce66"/>
    </> },
];
const tools = new Map([
  ['pm', 0], ['planner', 0], ['coordinator', 0], ['architect', 1],
  ['frontend', 1], ['designer', 1], ['ui', 1],
  ['backend', 2], ['builder', 2], ['developer', 2], ['infrastructure', 2], ['toolsmith', 2],
  ['qa', 3], ['tester', 3], ['verifier', 3],
  ['reviewer', 4], ['inspector', 4], ['auditor', 4],
]);

const marks = new Map([['architect', 'AR'], ['infrastructure', 'OPS'], ['system_coordinator', 'SC'],
  ['system_inspector', 'SI'], ['explainer', 'EX']]);

export function Robot({ role, working, blocked = false }: { role: string; working: boolean; blocked?: boolean }) {
  const uid = useId().replace(/[^a-zA-Z0-9_-]/g, '') + '-';
  const hash = Array.from(role).reduce((n, c) => (31 * n + c.codePointAt(0)!) >>> 0, 0);
  const known = role.toLowerCase().split(/[-_.]/).map(part => tools.get(part)).find(v => v !== undefined);
  const i = known ?? hash % styles.length;
  const { color, d, badge, w, angle, hat } = styles[i];
  const mark = marks.get(role.toLowerCase());
  const single = i === 3;
  const inspector = i === 4;
  return <svg aria-hidden="true" viewBox="-100 -144 200 192"
    className={`robot tool-${i} ${working ? 'working' : blocked ? 'stalled' : ''}`}
    style={{ color: known === undefined || mark ? `hsl(${hash % 360} 53% 62%)` : color }}>
            <defs>
        <pattern id={`${uid}stripe`} width="12" height="12" patternUnits="userSpaceOnUse" patternTransform="rotate(28)">
          <rect width="12" height="12" fill="#ffc451"/>
          <rect width="6" height="12" fill="#304343"/>
        </pattern>
        <g id={`${uid}wheel`}>
          <circle r="9" fill="#84928a"/>
          <circle r="3.4" fill="#e3dec0"/>
        </g>
        <g id={`${uid}tread`}>
          <rect x="-39" y="-13" width="78" height="26" rx="13" fill="#243938"/>
          <rect x="-36" y="-10" width="72" height="20" rx="10" fill="none" stroke="#82958a" strokeDasharray="3 4"/>
          <use href={`#${uid}wheel`} x="-24"/>
          <use href={`#${uid}wheel`} x="24"/>
          <circle r="6" fill="#b6bca5"/>
        </g>
        <g id={`${uid}bolt`}>
          <circle r="2.7" fill="#e9e4ca" strokeWidth="1.5"/>
          <path d="M-1 1L1 -1" strokeWidth="1"/>
        </g>
        <g id={`${uid}tool1`}>
          <rect x="-13" y="-23" width="30" height="43" rx="3" fill="#9d633b"/>
          <rect x="-10" y="-19" width="24" height="35" fill="#fff4d3" strokeWidth="1.4"/>
          <rect x="-4" y="-25" width="13" height="8" rx="2" fill="#bcc5b8"/>
          <path d="M-5 -9H9M-5 -2H7M-5 5L-1 9 7 2" fill="none" stroke="#287e70" strokeWidth="2"/>
        </g>
        <g id={`${uid}tool2`}>
          <path d="M-4 13L-6 -19 0 -30 6 -19 4 13Z" fill="#ffd274"/>
          <path d="M-3 -24L0 -30 3 -24M0 -18V10" strokeWidth="2"/>
          <rect x="-6" y="10" width="12" height="10" rx="2" fill="#ef795b"/>
        </g>
        <g id={`${uid}tool3`}>
          <path d="M-4 19V-8Q-18 -16 -6 -29L-5 -18 5 -18 6 -29Q18 -16 4 -8V19Q0 24 -4 19Z" fill="#bdc9c4"/>
          <circle cy="16" r="1.6"/>
        </g>
        <g id={`${uid}tool4`}>
          <path d="M0 -3V19" strokeWidth="9"/>
          <path d="M0 -3V19" stroke="#c28347" strokeWidth="4"/>
          <circle cy="-17" r="17" fill="#e8b755"/>
          <circle cy="-17" r="12.5" fill="#96d9da"/>
          <path d="M-8 -17Q-7 -24 0 -25" fill="none" stroke="white"/>
        </g>
        <g id={`${uid}tool5`}>
          <path d="M-5 1V-9C-23 -27 21 -27 5 -9V1Z" fill="#b34f34"/>
          <path d="M-14 12V4L-6 -1H6L14 4V12Z" fill="#efc472"/>
          <rect x="-15" y="11" width="30" height="6" rx="2" fill="#3b4440"/>
        </g>
      </defs>
      <ellipse cx="5" cy="14" rx="83" ry="28" fill="#51543f" opacity=".18"/>
      <g className="ink">
        <path d="M-80 0V11A80 27 0 0 0 80 11V0Z" fill="#445955"/>
        <path d="M-77 13Q0 52 77 13" fill="none" stroke="#bcc7ac" strokeWidth="2"/>
        <ellipse rx="80" ry="27" fill="#b7c3af"/>
        <ellipse rx="68" ry="21" fill="#82998d" stroke="#e8e4c9" strokeWidth="2"/>
        <ellipse cy="4" rx="51" ry="13" fill="#465c54" stroke="none"/>
        <g>
          <use href={`#${uid}tread`} x="6" y="-14"/>
          <use href={`#${uid}tread`} x="-6" y="-5"/>
          <rect x="-20" y="-66" width="39" height="19" fill="#384d49"/>
          <path d="M-29 -54L-18 -60H34L40 -54V-24L30 -15H-26Z" fill={d}/>
          <rect x="-31" y="-55" width="62" height="40" rx="6" fill="currentColor"/>
          <path d="M-25 -51H24" stroke="#fff3bd" opacity=".72"/>
          <use href={`#${uid}bolt`} x="-24" y="-22"/>
          <use href={`#${uid}bolt`} x="24" y="-22"/>
          <rect x="-20" y="-46" width="40" height="21" rx="3" fill="#263f3e"/>
          <text y="-31" textAnchor="middle" stroke="none" fill="#fff0c8" fontSize="13" fontFamily="monospace" fontWeight="bold">{mark ?? (known === undefined ? Array.from(role).slice(0, 2).join('') : badge)}</text>
          <path d="M-32 -43L-46 -38 -44 -23" strokeWidth="13" fill="none"/>
          <path d="M-32 -43L-46 -38 -44 -23" stroke="#94a69f" strokeWidth="7" fill="none"/>
          <circle cx="-34" cy="-45" r="8" fill={d}/>
          <path d="M-51 -15Q-57 -29 -44 -29T-37 -15L-43 -21Z" fill="#bfccba"/>
          <g className="head">
            <rect x={-w+5} y="-101" width={w * 2} height="44" rx="12" fill={d}/>
            <rect x={-w} y="-102" width={w*2} height="44" rx={single ? 22 : 9} fill="currentColor"/>
            <path d={`M${-w+7} -63H${w-7}`} stroke={d} strokeWidth="3"/>
            <rect x={-w-5} y="-87" width="9" height="19" rx="4" fill="#bac6b8"/>
            <rect x={w-4} y="-87" width="9" height="19" rx="4" fill={d}/>
            {hat(uid)}
            {single ? <>
              <circle cy="-78" r="21" fill="#f9e2a5"/>
              <circle cy="-78" r="16" fill="#193c3d"/>
              <g>
                <circle cy="-78" r="11" fill="#72ddd6"/>
                <circle cy="-78" r="6"/>
                <circle cx="4" cy="-83" r="3" fill="white" stroke="none"/>
              </g>
            </> : <>
              <rect x={-w+6} y="-89" width={w * 2 - 12} height="24" rx="10" fill="#193635"/>
              <g fill="#ffec9f" stroke="none">
                <rect x="-16" y="-83" width="7" height="13" rx="3"/>
                <rect x="9" y="-83" width="7" height="13" rx="3"/>
              </g>
            </>}
            {inspector && <>
              <circle cx="13" cy="-77" r="11" stroke="#ffd97f" strokeWidth="2" fill="none"/>
              <path d="M23 -74L30 -62" stroke="#fbd374" strokeWidth="2"/>
            </>}
          </g>
          <g className="arm">
            <path d="M31 -43L45 -34 59 -46" strokeWidth="13" fill="none"/>
            <path d="M31 -43L45 -34 59 -46" strokeWidth="7" stroke="#bec8b7" fill="none"/>
            <circle cx="32" cy="-44" r="8" fill={d}/>
            <use href={`#${uid}bolt`} x="32" y="-44"/>
            <circle cx="59" cy="-46" r="8" fill="#415553"/>
            <use href={`#${uid}tool${i+1}`} transform={`translate(62 -50) rotate(${angle})`}/>
          </g>
        </g>
      </g>
    </svg>;
}

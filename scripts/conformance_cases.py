"""Required external checks. Keep the expected results independent of the reports under test."""

from pathlib import Path

# These synthetic pins belong to the external test driver, never the candidate Maven module.
PROFILES = {
    'filing-alias/1.0': '1e39e2d127886a91e5e882a0f27c688db5e02428d548b014e6d3172cc28ddd94',
    'workflows/1.2': '04e1ff22deb35d97e320b2473e092814d9ffa6fcbe28f7e1b10729dc6fe1b437',
    'workflows/1.0': '9ce3288ab939097b418821fcb84a020846bbf9fe6f2268d3e2796657035d7cf6',
    'workflows/1.1': '4da20ba31fd318543e4eb76761f7a7bbe26809e69ce09312bea0eeafd7eb93d5',
    'filing/1.0': 'c50eb925f9740167cc9cba229cb505348a1757bad3b0ed45867301268f722e7a',
    'filing/1.1': '0f0641e1215f8d3a79544c6d632af24e47670e65569599e15ed2e6707413f721',
    'project/1.0': '7caed2081d72bff0ef838c2b9868826179b54b352dea6c8cac7484cc8342a1d0',
    'crm/1.0': '0f6b1012d558d4f8e79171b009f1fbf875c53731bb0836e4112ed7c0f589b8cf',
}


def review(name):
    if name == 'crm':
        key = 'crm/1.0'
    elif name in ('project', 'history', 'remodelled') or name.startswith('dependency-'):
        key = 'project/1.0'
    elif name == 'profile-wrong-application':
        key = 'crm/1.0'
    elif name in ('greenfield', 'profile-before-parcel'):
        key = 'workflows/1.0'
    elif name in ('extra-route', 'extra-proven'):
        key = 'filing-alias/1.0'
    elif name in ('multi-workflow', 'multi-unproved', 'multi-cross-scope', 'history-tamper'):
        key = 'workflows/1.2'
    elif name == 'profile-upgrade':
        key = 'filing/1.1'
    else:
        key = 'filing/1.0'
    return Path(__file__).resolve().parents[1] / 'qualification/profiles' / key, PROFILES[key]


def review_environment(env, name, enabled):
    for key in ('KERNEL_CONFORMANCE_REVIEW', 'KERNEL_CONFORMANCE_APPROVAL_SHA256',
                'KERNEL_CONFORMANCE_FIXTURE_SHA256', 'KERNEL_CONFORMANCE_ADMISSION_RUN'):
        env.pop(key, None)
    if enabled and name != 'profile-missing':
        path, pin = review(name)
        env.update(KERNEL_CONFORMANCE_REVIEW=str(path),
                   KERNEL_CONFORMANCE_FIXTURE_SHA256='0' * 64 if name == 'profile-unapproved' else pin)
    return env


ORDINARY = 128
ENABLED = 135
CASES = {
    'adoption': ('disabled', '', 5),
    'baseline': ('pass', '', ENABLED),
    'package-second-main': ('pass', '', ENABLED),
    'package-non-entry': ('fail', 'SK008', 0),
    'package-other-main': ('fail', 'SK008', 0),
    'incremental-disabled': ('disabled', '', ORDINARY),
    'presentation': ('pass', '', ENABLED),
    'remodelled': ('pass', '', ENABLED + 1),
    'crm': ('fail', 'SK002', 227),
    'profile-upgrade': ('pass', '', ENABLED),
    'greenfield': ('pass', '', ENABLED),
    'multi-workflow': ('pass', '', ENABLED),
    'history-tamper': ('rejected', 'SK007', ENABLED - 1),
    'multi-unproved': ('fail', 'SK009', ENABLED),
    'multi-cross-scope': ('fail', 'SK002', ENABLED),
    'profile-before-parcel': ('rejected', 'SK007', 0),
    'profile-missing': ('rejected', 'SK007', 0),
    'profile-unapproved': ('rejected', 'SK007', 0),
    'profile-modified': ('rejected', 'SK007', 0),
    'profile-wrong-application': ('rejected', 'SK007', 0),
    'profile-obsolete': ('rejected', 'SK007', 0),
    'wrong-transition': ('rejected', 'SK009', ENABLED - 1),
    'missing-goal': ('rejected', 'SK009', 0),
    'skipped': ('fail', 'SK009', 0),
    'stale': ('fail', 'SK009', 0),
    'mismatched-hash': ('fail', 'SK008', ENABLED),
    'mismatched-hash-false': ('disabled', '', ORDINARY),
    'wrong-runtime': ('fail', 'SK008', ENABLED),
    'wrong-generator': ('fail', 'SK008', ENABLED),
    'dependency-positive': ('pass', '', ENABLED + 1),
    'direct-projector': ('fail', 'SK001', ENABLED),
    'eligibility': ('fail', 'SK004', ENABLED),
    'unresolved': ('fail', 'SK006', ENABLED),
    'second-owner': ('rejected', 'SK005', ENABLED),
    'extra-route': ('fail', 'SK009', ENABLED),
    'extra-proven': ('pass', '', ENABLED),
    'denial-body': ('rejected', 'SK009', ENABLED - 1),
    'denial-header': ('rejected', 'SK009', ENABLED - 1),
    'migration-tamper': ('rejected', 'SK007', ENABLED - 1),
}
REQUIRED_DETAILS = {
    'package-non-entry': ('Start-Class', 'LedgerlingPresentation', 'public static void main(String[])'),
    'package-other-main': ('Start-Class', 'expected=io.github.gmcnicol.ledgerling.LedgerlingApplication',
                           'actual=io.github.gmcnicol.ledgerling.OtherLauncher'),
    'history-tamper': ('invalid historical rows for V1', 'restore the pinned synthetic predecessor'),
    'multi-cross-scope': ('packProjector', 'writes ledger_filing_change', 'PROJECTOR', 'isolate the canonical mutation'),
    'multi-unproved': ('mismatched JUnit evidence', 'ShippingActions.ship', 'accept-worker'),
    'profile-before-parcel': ('profile=workflows', 'observed=ca79e6af', 'independently pinned profile'),
    'profile-missing': ('ledgerling', 'missing-or-ambiguous', 'independently pinned profile'),
    'profile-unapproved': ('ledgerling', 'expected=' + '0' * 64, 'independently pinned profile'),
    'profile-modified': ('ledgerling', 'profile=filing', 'independently pinned profile'),
    'profile-wrong-application': ('ledgerling', 'keep-in-touch-crm', 'independently pinned profile'),
    'profile-obsolete': ('ledgerling', 'profile=filing', 'observed=33a34c8e', 'independently pinned profile'),
    'wrong-transition': ('wrong projected row', 'POST /presentation/intents/', 'check handler'),
    'crm': ('CrmContactQueries', 'crm_contact', 'crm_contact_engagement_projection', 'SK003', 'contacts return'),
    'missing-goal': ('bind', 'conformance to verify'),
    'skipped': ('contract',),
    'stale': ('contract',),
    'mismatched-hash': ('saas-kernel-acceptance-contract:',),
    'wrong-runtime': ('saas-kernel:',),
    'wrong-generator': ('saas-kernel-taxi-generator:',),
    'direct-projector': ('ExtraOperation.bypass', 'TypedEventProjector.project', 'use Kernel evaluation'),
    'eligibility': ('ExtraOperation.decide', 'TypedApplicabilityPolicy.isApplicable', 'use Kernel evaluation'),
    'unresolved': ('ExtraOperation.run', 'Runnable.run', 'bind an inspected implementation'),
    'second-owner': ('public.ledger_record.reference', 'retain one canonical value'),
    'extra-route': ('GET /presentation/extra',),
    'denial-body': ('denial', 'body'),
    'denial-header': ('unexpected response header',),
    'migration-tamper': ('V2__create_filing_projection.sql', 'restore'),
}
for name, owner, table in (
    ('project', 'DirectProject.create', 'project'), ('history', 'DirectHistory.append', 'shared_history'),
    ('dependency-project', 'ActionHelper.extra', 'project'), ('dependency-history', 'ActionHelper.extra', 'shared_history'),
):
    CASES[name] = ('fail', 'SK002', ENABLED + 1)
    REQUIRED_DETAILS[name] = (owner, 'JdbcTemplate.update', 'writes ' + table, 'use Kernel execution')
    for suffix in ('-omitted', '-false'):
        CASES[name + suffix] = ('disabled', '', ORDINARY + 1)
for name in ('logging', 'second-output'):
    CASES[name] = ('fail', 'SK003', ENABLED)
    REQUIRED_DETAILS[name] = ('JdbcTemplate.queryForObject', 'Logger.log', 'release')
    for suffix in ('-omitted', '-false'):
        CASES[name + suffix] = ('disabled', '', ORDINARY)

# Only post-test archive mutations share a control. Source changes require a fresh lifecycle.
PACKAGE_CONTROLS = {'package-non-entry': 'baseline', 'package-other-main': 'package-second-main'}
for name, target in (
    ('changed', 'spring-jdbc'), ('removed', 'spring-jdbc'), ('added', 'unexpected.jar'),
    ('renamed', 'spring-jdbc'), ('duplicate', 'spring-jdbc'), ('policy', 'policies.cedar'),
    ('index', 'semantic-index.properties'), ('resource', 'application.properties'),
):
    CASES['package-' + name] = ('fail', 'SK008', 0)
    REQUIRED_DETAILS['package-' + name] = (target,)
    PACKAGE_CONTROLS['package-' + name] = 'baseline'

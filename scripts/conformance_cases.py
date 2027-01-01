"""Required external checks. Keep the expected results independent of the reports under test."""

from pathlib import Path

# These synthetic pins belong to the external test driver, never the candidate Maven module.
PROFILES = {
    'filing-alias/1.0': '90c34911967deeac8d41fe1ab3f2177e52a8242c4c36158526e69de36db38e20',
    'workflows/1.2': 'ccf4cb4d3be5e4791a9f3ca92221ded0f70eefe3d8293c033c3634ef249f46b2',
    'workflows/1.0': '05c4d18401fa16f9d4106beefb012a58e92ad1b1ba8b0d5801be9d45b7c180f4',
    'workflows/1.1': '27f83f34aa9a2139282c9adb9ed4f78242b51979982aa9580048b47bd7f272d1',
    'filing/1.0': 'af0e94545bddc3eb2583d916f76b4c9c4ec9ad72f4dadc4eac92d09e11b8c66b',
    'filing/1.1': '74c0ad51e65b232ab2b39670994c82c5545104f40b4b6860f06235a92c9b8c98',
    'project/1.0': '877ba0e5b5dc7c8b0df754bfddf4e704d9ae26ef5dfee36a675349c5dea0dab2',
    'crm/1.0': 'fa8ff4ea6c4a038da23f39f1ab933e4a296b916f6e5f4d96dc2a8c725008364c',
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
    'mismatched-hash': ('fail', 'SK008', 0),
    'mismatched-hash-false': ('disabled', '', ORDINARY),
    'wrong-runtime': ('fail', 'SK008', 0),
    'wrong-generator': ('fail', 'SK008', 0),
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
    'profile-before-parcel': ('profile=workflows', 'observed=95e6a185', 'independently pinned profile'),
    'profile-missing': ('ledgerling', 'missing-or-ambiguous', 'independently pinned profile'),
    'profile-unapproved': ('ledgerling', 'expected=' + '0' * 64, 'independently pinned profile'),
    'profile-modified': ('ledgerling', 'profile=filing', 'independently pinned profile'),
    'profile-wrong-application': ('ledgerling', 'keep-in-touch-crm', 'independently pinned profile'),
    'profile-obsolete': ('ledgerling', 'profile=filing', 'observed=41b4b854', 'independently pinned profile'),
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

PIN_PROBES = {'mismatched-hash': 'saas-kernel-acceptance-contract', 'wrong-runtime': 'saas-kernel',
              'wrong-generator': 'saas-kernel-taxi-generator'}
PROBE_CONTROLS = {**PACKAGE_CONTROLS, **dict.fromkeys(PIN_PROBES, 'baseline')}

# Keep incremental reruns, packaging controls and projector comparisons in their original workspaces.
SHARDS = {
    'controls': {'adoption', 'baseline', 'incremental-disabled', 'package-second-main', 'presentation',
                 'stale', 'skipped', 'crm', 'mismatched-hash-false', 'missing-goal', *PROBE_CONTROLS},
    'projects': {'remodelled', 'dependency-positive', 'project', 'history', 'dependency-project',
                 'dependency-history', 'project-omitted', 'history-false', 'dependency-project-omitted'},
    'workflows': {'profile-upgrade', 'greenfield', 'multi-workflow', 'history-tamper', 'multi-unproved',
                  'multi-cross-scope', 'migration-tamper', 'second-owner', 'profile-before-parcel', 'profile-missing',
                  'profile-unapproved', 'profile-modified', 'profile-wrong-application', 'profile-obsolete'},
    'operations': {'direct-projector', 'eligibility', 'unresolved', 'extra-route', 'extra-proven',
                   'denial-body', 'denial-header', 'wrong-transition'},
    'disclosure': {'logging', 'logging-false', 'logging-omitted', 'second-output', 'second-output-false',
                   'second-output-omitted', 'project-false', 'history-omitted', 'dependency-project-false',
                   'dependency-history-omitted', 'dependency-history-false'},
}


def check_inventories(directory):
    """Compare across runners only after every case has supplied its own fresh test results."""
    def names(case):
        return (directory / case / 'cases.txt').read_text().splitlines()

    baseline = names('baseline')
    for name, (status, _, tests) in CASES.items():
        if not tests or name in ('adoption', 'crm') or status == 'rejected':
            continue
        wanted = baseline
        if name.startswith(('project', 'history', 'dependency-')) or name == 'remodelled':
            wanted = [n.replace('Filing', 'Project') for n in baseline]
            wanted.append('io.github.gmcnicol.ledgerling.TypedWorkflowTests.approvesProjectAndStartsDeliveryWithSharedHistory')
        if status == 'disabled':
            wanted = [n for n in wanted if not n.startswith('io.github.gmcnicol.ledgerling.StorageLifecycleTests.')]
        if sorted(names(name)) != sorted(wanted):
            raise ValueError(f'{name}: passing test cases differ from expected baseline')
